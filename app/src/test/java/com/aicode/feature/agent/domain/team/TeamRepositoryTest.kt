package com.aicode.feature.agent.domain.team

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aicode.core.util.FileLogger
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class TeamRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var filesDir: File
    private lateinit var context: Context
    private val json = Json { encodeDefaults = true }

    @Before fun setUp() {
        filesDir = temp.newFolder("files")
        context = mockk()
        every { context.filesDir } returns filesDir
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
    }

    @After fun tearDown() = unmockkObject(FileLogger)

    @Test fun restartRestoresPausedRunWithQueuedTasks() = runTest {
        val saved = pausedRunWithTask()
        val restarted = TeamRepository(context)

        restarted.initialize()

        assertEquals(saved, restarted.get("team"))
        assertEquals(0, restarted.get("team")?.dispatchCount)
        assertEquals(listOf("module"), restarted.get("team")?.tasks?.map { it.id })
    }

    @Test fun corruptPrimaryFallsBackToBackupWithoutLosingQueuedTasks() = runTest {
        pausedRunWithTask()
        val primary = record("team.json")
        primary.copyTo(record("team.json.bak"))
        primary.writeText("{broken")
        val restarted = TeamRepository(context)

        restarted.initialize()
        val restored = restarted.get("team")

        assertNotNull(restored)
        assertEquals(TeamStatus.PAUSED, restored?.status)
        assertEquals(0, restored?.dispatchCount)
        assertEquals(listOf("module"), restored?.tasks?.map { it.id })
        assertEquals("team", json.decodeFromString<TeamRun>(primary.readText()).id)
        assertTrue(directory().listFiles().orEmpty().any { it.name.startsWith(".corrupt-") })
    }

    @Test fun incompatibleAndCorruptRecordsAreQuarantinedWithoutHidingHealthyRuns() = runTest {
        val repository = TeamRepository(context)
        val created = TeamTransitions.create("healthy", "root", "coord", "goal", TeamExecutionPolicy.PROVIDER_ID)
        repository.create(created)
        val healthy = repository.update(created.id) {
            TeamTransitions.pause(it, "Already idle before restart")
        }
        val future = json.parseToJsonElement(json.encodeToString(healthy.copy(id = "future"))).jsonObject +
            mapOf("future_field" to JsonPrimitive("not-understood"))
        record("future.json").writeText(JsonObject(future).toString())
        record("broken.json").writeText("{broken")
        record("broken.json.bak").writeText("{also-broken")

        val restarted = TeamRepository(context)
        restarted.initialize()

        assertEquals(healthy, restarted.get("healthy"))
        assertEquals(null, restarted.get("future"))
        assertEquals(null, restarted.get("broken"))
        assertFalse(record("future.json").exists())
        assertFalse(record("broken.json").exists())
        assertFalse(record("broken.json.bak").exists())
        assertEquals(3, directory().listFiles().orEmpty().count { it.name.startsWith(".corrupt-") })

        val secondRestart = TeamRepository(context)
        secondRestart.initialize()
        assertEquals(healthy, secondRestart.get("healthy"))
    }

    private suspend fun pausedRunWithTask(): TeamRun {
        val repository = TeamRepository(context)
        val created = TeamTransitions.create("team", "root", "coord", "goal", TeamExecutionPolicy.PROVIDER_ID)
        repository.create(created)
        repository.update(created.id) {
            TeamTransitions.addTasks(it, listOf(TeamTask("module", "Module", "Implement and verify")))
        }
        return repository.update(created.id) {
            TeamTransitions.pause(it, "No free sub-agent slot for initial tasks")
        }
    }

    private fun directory() = File(filesDir, "team-runs")
    private fun record(name: String) = File(directory(), name).apply { parentFile.mkdirs() }
}
