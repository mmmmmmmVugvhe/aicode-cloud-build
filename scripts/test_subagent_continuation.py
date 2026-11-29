#!/usr/bin/env python3
"""Run small offline JVM regressions; do not build or install an APK."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
import test_subagent_nudge as helper


def declaration(text, name):
    start = text.index('data class ' + name + '(')
    end = text.index('\n)', start) + 2
    return text[start:end] + '\n'


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--output', required=True)
    out = Path(parser.parse_args().output)
    out.mkdir(parents=True, exist_ok=True)
    if (out / 'report.json').exists():
        raise SystemExit('Preserve existing verification evidence; choose a fresh output directory')

    main_root = ROOT / 'app/src/main/java/com/aicode/feature/agent'
    test_root = ROOT / 'app/src/test/java/com/aicode/feature/agent'
    production = [
        main_root / 'domain/session/AgentRunStateStore.kt',
        main_root / 'domain/tool/subagent/SubagentRunState.kt',
        main_root / 'presentation/run/ContinuationRequestPolicy.kt',
    ]
    tests = [
        test_root / 'domain/session/AgentRunStateStoreTest.kt',
        test_root / 'domain/tool/subagent/SubagentRunStateTest.kt',
        test_root / 'presentation/run/ContinuationRequestPolicyTest.kt',
    ]
    ui_file = main_root / 'presentation/AgentUiModels.kt'
    model_file = main_root / 'domain/model/AgentMessage.kt'
    generated_ui = out / 'ProductionQueueDtos.kt'
    generated_ui.write_text(
        'package com.aicode.feature.agent.presentation\n'
        'import com.aicode.feature.agent.domain.model.AgentImage\n'
        + declaration(ui_file.read_text(), 'AgentAttachment') + '\n'
        + declaration(ui_file.read_text(), 'QueuedRequest')
    )
    generated_image = out / 'ProductionImageDto.kt'
    generated_image.write_text('package com.aicode.feature.agent.domain.model\n'
                               + declaration(model_file.read_text(), 'AgentImage'))
    # DTO declarations are copied verbatim. Unrelated Compose UI declarations are
    # excluded; no replacement application logic or hand-written mocks are used.
    watched = production + tests + [ui_file, model_file]
    hashes = {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest() for p in watched}
    compiler = [helper.cached('org.jetbrains.kotlin', n, v) for n, v in [
        ('kotlin-compiler-embeddable', '2.2.21'), ('kotlin-stdlib', '2.2.21'),
        ('kotlin-script-runtime', '2.2.21'), ('kotlin-reflect', '1.6.10'),
        ('kotlin-daemon-embeddable', '2.2.21')]]
    compiler += [helper.cached('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.8.0'),
                 helper.cached('org.jetbrains', 'annotations', '23.0.0')]
    deps = [helper.cached(*v) for v in [
        ('org.jetbrains.kotlin', 'kotlin-stdlib', '2.2.21'),
        ('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.10.2'),
        ('org.jetbrains.kotlinx', 'kotlinx-coroutines-test-jvm', '1.10.2'),
        ('javax.inject', 'javax.inject', '1'), ('junit', 'junit', '4.13.2'),
        ('org.hamcrest', 'hamcrest-core', '1.3'), ('org.jetbrains', 'annotations', '23.0.0')]]
    artifact = out / 'current-continuation-tests.jar'
    cpus = helper.efficient_cpus()
    cp = os.pathsep.join(map(str, deps))
    compiled = helper.run_java('/usr/lib/jvm/java-17-openjdk/bin/java', [
        '-cp', os.pathsep.join(map(str, compiler)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-no-stdlib', '-no-reflect', '-jvm-target', '17', '-classpath', cp,
        '-d', artifact, *production, generated_ui, generated_image, *tests
    ], 256, 128, cpus)
    (out / 'compile.log').write_text(compiled.stdout + compiled.stderr)
    report = {'sourceSha256': hashes, 'compileExitCode': compiled.returncode,
              'gradleStarted': False, 'apkBuilt': False, 'installedAppChanged': False,
              'liveModelRequests': 0,
              'scope': 'Current state store, state mapping and continuation queue policy only',
              'notVerified': ['full App compilation', 'TaskTool integration tests',
                              'installed App behaviour after these source edits']}
    if compiled.returncode == 0:
        tested = helper.run_java('/usr/lib/jvm/java-17-openjdk/bin/java', [
            '-cp', os.pathsep.join([str(artifact), cp]), 'org.junit.runner.JUnitCore',
            'com.aicode.feature.agent.domain.session.AgentRunStateStoreTest',
            'com.aicode.feature.agent.domain.tool.subagent.SubagentRunStateTest',
            'com.aicode.feature.agent.presentation.run.ContinuationRequestPolicyTest'
        ], 192, 96, cpus)
        output = tested.stdout + tested.stderr
        (out / 'tests.log').write_text(output)
        passed = re.search(r'OK \((\d+) tests?\)', output)
        failed = re.search(r'Tests run: (\d+),\s+Failures: (\d+)', output)
        report.update(testExitCode=tested.returncode,
                      testsRun=int(passed.group(1)) if passed else int(failed.group(1)) if failed else None,
                      failures=int(failed.group(2)) if failed else 0 if passed else None)
        print(output[-8000:])
    else:
        print((compiled.stdout + compiled.stderr)[-8000:])
    assert hashes == {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest() for p in watched}
    if artifact.exists():
        report['testArtifactSha256'] = hashlib.sha256(artifact.read_bytes()).hexdigest()
    resources = {}
    for folder in ['values', 'values-en']:
        xml = ET.parse(ROOT / 'app/src/main/res' / folder / 'strings.xml')
        value = next(e.text for e in xml.getroot() if e.get('name') == 'subagent_card_status_completed')
        resources[folder] = value
    report['cardLabel'] = resources
    manager = (main_root / 'presentation/run/AgentRunManager.kt').read_text()
    tool = (main_root / 'domain/tool/subagent/TaskTool.kt').read_text()
    report['staticWiringOnly'] = {
        'queueCallSites': manager.count('ContinuationRequestPolicy.append('),
        'taskUsesStateMapper': 'SubagentRunState.resolve(active, run)' in tool,
        'taskReportsErrorAndRunTimes': all('put("' + f + '"' in tool for f in ['error', 'startedAt', 'finishedAt']),
    }
    (out / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2))
    print(json.dumps(report, ensure_ascii=False))
    return report.get('testExitCode', compiled.returncode)


if __name__ == '__main__':
    raise SystemExit(main())
