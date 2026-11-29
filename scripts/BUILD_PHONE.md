# Phone-safe local builds

Use `python3 scripts/build_phone.py` rather than invoking Gradle directly on a phone that is running other work. Start with `--dry-run` to inspect available memory and the limits; this mode does not start Gradle.

```sh
python3 scripts/build_phone.py --dry-run
python3 scripts/build_phone.py
python3 scripts/build_phone.py -- :app:testArmsoloBetaUnitTest --tests '*PluginWebWorkspaceRequestTest'
```

When invoking from the outer AiCode environment, pass the complete shell command to fastx:

```sh
fastx 'cd /root/workspace/aicode-src-tmp/AiCode-main && python3 scripts/build_phone.py --dry-run'
```

The wrapper builds one existing beta ARM variant, uses one Gradle worker, disables project parallel builds, limits the child JVM to a 2 GiB heap, two visible CPUs and one GC thread, lowers the child process priority, and refuses to start unless `/proc/meminfo` reports at least 3.5 GiB available. It reuses Gradle/Kotlin caches and the verified ARM AAPT2 in `~/.cache/aicode-phone-build/aapt2`; it does not clean caches, download dependencies, install/uninstall an APK, stop other processes, or restart AiCode. Existing beta version metadata is carried forward unless an explicit version parameter is supplied.

When the user explicitly requests continuing with limited memory, `--low-memory` uses a separate 1.5 GiB start threshold, one CPU, a 1 GiB heap, Serial GC and nice 19. Every three seconds it samples memory; three consecutive readings below 512 MiB stop only the Gradle daemon carrying this build's unique JVM marker. It never signals a process group or another build. The default mode is unchanged. See [the full Chinese guide](../PHONE_BUILD.md).

The log remains at `.gradle/phone-build/latest.log`. The project-specific lock is in `/tmp`, since Android workspace FUSE rejects `flock`.

This is a resource-limited build wrapper, not an operating-system memory reservation. Background apps can still consume memory. If a full cold build is needed, prefer an existing computer/remote build machine. If local available memory is below the threshold, the wrapper exits without starting Gradle.
