package com.aicode.feature.agent.domain.team

import android.content.Context
import android.util.AtomicFile
import com.aicode.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Singleton
class TeamRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val mutex = Mutex()
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }
    private val directory = File(context.filesDir, "team-runs")
    private val _runs = MutableStateFlow<List<TeamRun>>(emptyList())
    val runs: StateFlow<List<TeamRun>> = _runs.asStateFlow()
    private var initialized = false

    suspend fun initialize() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (initialized) return@withLock
            ensureDirectory()
            val loaded = linkedMapOf<String, TeamRun>()
            val files = directory.listFiles() ?: throw IOException("Unable to list team run directory")
            val ids = files.mapNotNull { file ->
                when {
                    file.name.endsWith(".json") -> file.name.removeSuffix(".json").takeIf(ID_PATTERN::matches)
                    file.name.endsWith(".json.bak") -> file.name.removeSuffix(".json.bak").takeIf(ID_PATTERN::matches)
                    else -> null
                }
            }.toSortedSet()
            ids.forEach { id ->
                val file = File(directory, "$id.json")
                val backup = File(directory, "$id.json.bak")
                var run: TeamRun? = null
                var restoredFromBackup = false
                listOf(file, backup).forEach { candidate ->
                    if (!candidate.exists()) return@forEach
                    if (!candidate.isFile || candidate.canonicalFile.parentFile != directory.canonicalFile) {
                        FileLogger.w(TAG, "Ignoring invalid team run path: ${candidate.name}")
                        return@forEach
                    }
                    try {
                        val decoded = candidate.inputStream().bufferedReader(Charsets.UTF_8).use { reader ->
                            json.decodeFromString<TeamRun>(reader.readText()).also(TeamTransitions::validate)
                        }
                        require(decoded.id == id) { "Team run id does not match its file name" }
                        if (run == null) {
                            run = decoded
                            restoredFromBackup = candidate == backup
                        }
                    } catch (error: SerializationException) {
                        FileLogger.w(TAG, "Quarantining unreadable team run ${candidate.name}", error)
                        quarantine(candidate)
                    } catch (error: IllegalArgumentException) {
                        FileLogger.w(TAG, "Quarantining incompatible team run ${candidate.name}", error)
                        quarantine(candidate)
                    } catch (error: IOException) {
                        FileLogger.w(TAG, "Unable to read team run ${candidate.name}; keeping it for the next restart", error)
                    }
                }
                val loadedRun = run ?: return@forEach
                val recovered = TeamTransitions.recover(loadedRun)
                if (recovered != loadedRun || (restoredFromBackup && !file.exists())) {
                    writeAtomically(recovered)
                }
                loaded[id] = recovered
            }
            _runs.value = loaded.values.sortedWith(compareByDescending<TeamRun> { it.updatedAt }.thenBy { it.id })
            initialized = true
        }
    }

    suspend fun get(id: String): TeamRun? = withContext(Dispatchers.IO) {
        require(ID_PATTERN.matches(id)) { "Invalid team run id" }
        ensureInitialized()
        mutex.withLock { _runs.value.firstOrNull { it.id == id } }
    }

    suspend fun forSession(sessionId: String): TeamRun? = withContext(Dispatchers.IO) {
        ensureInitialized()
        mutex.withLock {
            _runs.value.firstOrNull { run ->
                run.rootSessionId == sessionId || run.coordinatorSessionId == sessionId ||
                    run.finalReviewSessionId == sessionId || run.tasks.any { task ->
                        task.sessionId == sessionId || task.reviewSessionId == sessionId || task.activeSessionId == sessionId
                    }
            }
        }
    }

    suspend fun create(run: TeamRun): TeamRun = withContext(Dispatchers.IO) {
        ensureInitialized()
        mutex.withLock {
            TeamTransitions.validate(run)
            require(run.revision == 1 && run.dispatchCount == 0 && run.tasks.isEmpty()) {
                "New team runs must be created with TeamTransitions.create before adding tasks"
            }
            require(_runs.value.none { it.id == run.id }) { "Team run already exists" }
            writeAtomically(run)
            _runs.value = sorted(_runs.value + run)
            run
        }
    }

    suspend fun save(run: TeamRun): TeamRun {
        val current = get(run.id)
        return if (current == null) create(run) else update(run.id) { run }
    }

    suspend fun update(id: String, transform: (TeamRun) -> TeamRun): TeamRun = withContext(Dispatchers.IO) {
        require(ID_PATTERN.matches(id)) { "Invalid team run id" }
        ensureInitialized()
        mutex.withLock {
            val current = _runs.value.firstOrNull { it.id == id } ?: throw NoSuchElementException("Unknown team run: $id")
            val updated = transform(current)
            require(updated.id == id) { "A team update cannot change its id" }
            if (updated == current) return@withLock current
            TeamTransitions.validate(updated)
            require(updated.revision == current.revision + 1) { "Team revision must increase by exactly one" }
            require(updated.createdAt == current.createdAt && updated.dispatchCount >= current.dispatchCount) {
                "Team creation time and dispatch budget are immutable"
            }
            require(updated.dispatchedSessionIds.take(current.dispatchedSessionIds.size) == current.dispatchedSessionIds) {
                "Dispatched session history is append-only"
            }
            writeAtomically(updated)
            _runs.value = sorted(_runs.value.map { if (it.id == id) updated else it })
            updated
        }
    }

    /** 终态团队记录允许被用户移除：删磁盘文件并从内存列表摘掉，卡片随之消失。 */
    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        require(ID_PATTERN.matches(id)) { "Invalid team run id" }
        ensureInitialized()
        mutex.withLock {
            val run = _runs.value.firstOrNull { it.id == id } ?: return@withLock
            require(run.status == TeamStatus.COMPLETED || run.status == TeamStatus.STOPPED) {
                "Only finished team runs can be removed"
            }
            File(directory, "$id.json").delete()
            File(directory, "$id.json.bak").delete()
            _runs.value = sorted(_runs.value.filterNot { it.id == id })
        }
    }

    suspend fun recoverInterrupted() = withContext(Dispatchers.IO) {
        ensureInitialized()
        mutex.withLock {
            val recovered = _runs.value.map { run ->
                val next = TeamTransitions.recover(run)
                if (next != run) writeAtomically(next)
                next
            }
            _runs.value = sorted(recovered)
        }
    }

    private suspend fun ensureInitialized() {
        if (!initialized) initialize()
    }

    private fun ensureDirectory() {
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Unable to create team run directory")
        }
        if (!directory.isDirectory || directory.canonicalFile == context.filesDir.canonicalFile) {
            throw IOException("Invalid team run directory")
        }
    }

    private fun writeAtomically(run: TeamRun) {
        TeamTransitions.validate(run)
        require(ID_PATTERN.matches(run.id)) { "Invalid team run id" }
        val base = File(directory, "${run.id}.json")
        require(base.canonicalFile.parentFile == directory.canonicalFile) { "Invalid team run file path" }
        val atomicFile = AtomicFile(base)
        var stream: java.io.FileOutputStream? = null
        try {
            stream = atomicFile.startWrite()
            stream.write(json.encodeToString(run).toByteArray(Charsets.UTF_8))
            stream.fd.sync()
            atomicFile.finishWrite(stream)
            stream = null
        } catch (failure: Exception) {
            if (stream != null) atomicFile.failWrite(stream)
            throw failure
        }
    }

    private fun quarantine(file: File) {
        val target = File(directory, ".corrupt-${System.currentTimeMillis()}-${UUID.randomUUID()}.json")
        val renamed = try {
            file.renameTo(target)
        } catch (error: SecurityException) {
            FileLogger.e(TAG, "Unable to quarantine corrupt team run ${file.name}; other records will still load", error)
            return
        }
        if (!renamed) {
            FileLogger.e(TAG, "Unable to quarantine corrupt team run ${file.name}; other records will still load")
        }
    }

    private fun sorted(runs: List<TeamRun>): List<TeamRun> =
        runs.sortedWith(compareByDescending<TeamRun> { it.updatedAt }.thenBy { it.id })

    private companion object {
        const val TAG = "TeamRepository"
        val ID_PATTERN = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
