"""Verify a completed beta build before copying it for delivery; never install."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import zipfile

from phone_build_limits import efficient_cpus, prepare_child

ROOT = Path(__file__).resolve().parent.parent


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def checked(command, timeout=60):
    cpus = efficient_cpus()[:1]
    result = subprocess.run(command, text=True, capture_output=True, timeout=timeout,
                            preexec_fn=lambda: prepare_child(cpus, 19))
    if result.returncode:
        raise RuntimeError('Verifier failed: ' + result.stderr[-1500:])
    return result.stdout


def cert_digest(apk, jar):
    java = str(Path(os.environ['JAVA_HOME']) / 'bin/java') if os.environ.get('JAVA_HOME') else 'java'
    text = checked([java, '-Xmx128m', '-XX:ActiveProcessorCount=1', '-jar', str(jar),
                    'verify', '--print-certs', str(apk)])
    matches = re.findall(r'Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]+)', text)
    if not matches:
        raise RuntimeError('No verified signer certificate digest')
    return sorted(value.lower() for value in matches)


def verify(apk, result_file, code, name, baseline):
    result = json.loads(result_file.read_text())
    if result.get('state') != 'finished' or result.get('exitCode') != 0:
        raise RuntimeError('Build has not completed successfully; refusing old APK')
    if result.get('requestedVersionCode', result.get('versionCode')) != code:
        raise RuntimeError('Build result belongs to another version')
    if apk.stat().st_mtime < result['startedEpoch']:
        raise RuntimeError('APK predates this build')
    aapt = Path.home() / '.cache/aicode-phone-build/aapt2'
    text = checked([str(aapt), 'dump', 'badging', str(apk)])
    match = re.search(r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", text)
    if not match or match.groups() != ('com.aicode.beta', str(code), name):
        raise RuntimeError('APK binary package/version mismatch')
    with zipfile.ZipFile(apk) as archive:
        if archive.testzip() is not None:
            raise RuntimeError('APK ZIP integrity failure')
        abis = {p.split('/')[1] for p in archive.namelist() if p.startswith('lib/') and p.endswith('.so')}
        if abis != {'arm64-v8a'}:
            raise RuntimeError('Unexpected APK native ABIs: ' + repr(abis))
    jar = ROOT.parent / 'android-sdk/build-tools/35.0.0/lib/apksigner.jar'
    certificate = cert_digest(apk, jar)
    if certificate != cert_digest(baseline, jar):
        raise RuntimeError('Signature differs from trusted previous APK')
    return {'package': 'com.aicode.beta', 'versionCode': code, 'versionName': name,
            'abis': sorted(abis), 'sha256': digest(apk), 'bytes': apk.stat().st_size,
            'signatureVerified': True, 'sameCertificateAsBaseline': True,
            'certificateSha256': certificate, 'installed': False}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--code', required=True, type=int)
    parser.add_argument('--name', required=True)
    parser.add_argument('--baseline', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--result-file', type=Path,
                        help='Explicit result from this build attempt; never use a stale result')
    args = parser.parse_args()
    apk = ROOT / 'app/build/outputs/apk/armsolo/beta/app-armsolo-beta.apk'
    result = args.result_file or ROOT / f'.gradle/phone-build/result-{args.code}.json'
    report = verify(apk, result, args.code, args.name, args.baseline)
    args.output.mkdir(parents=True, exist_ok=True)
    target = args.output / f'AiCode-{args.name}-beta-arm64.apk'
    if target.exists() and digest(target) != report['sha256']:
        raise RuntimeError('Refusing to overwrite a different delivered APK')
    shutil.copy2(apk, target)
    if digest(target) != report['sha256']:
        raise RuntimeError('Delivery copy checksum mismatch')
    report['deliveryPath'] = str(target)
    (args.output / 'verification.json').write_text(json.dumps(report, ensure_ascii=False, indent=2))
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
