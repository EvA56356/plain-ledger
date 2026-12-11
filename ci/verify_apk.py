"""Verify one Actions APK against its checked-out source; never print tool output."""
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

ANDROID = '{http://schemas.android.com/apk/res/android}'
MODEL_PREFIX = 'assets/mlkit-google-ocr-models/'
PROFILE_ASSETS = {'assets/dexopt/baseline.prof', 'assets/dexopt/baseline.profm'}
FORBIDDEN_MARKERS = (
    b'cn.plainledger.paymentfixture', b'cn/plainledger/paymentfixture',
    b'.reliabilityqa', b'FixtureActivity', b'Lcn/plainledger/LocalOcrTest;',
    b'__fixture', b'fixtureReceipt', b'injectPayment',
    b'androidx.test.runner.AndroidJUnitRunner',
)
PRIVATE_SUFFIXES = {'.db', '.sqlite', '.sqlite3', '.keystore', '.jks', '.p12', '.pfx', '.pem', '.key'}
PRIVATE_NAMES = ('private-test-images', 'privateimages', 'private-images', 'paymentfixture',
                 'reliabilityqa', 'fixture-target', 'receipt1.', 'receipt2.', 'receipt3.', 'receipt4.')


def load_config():
    return json.loads(Path(__file__).with_name('variants.json').read_text(encoding='utf-8'))


def digest(data):
    return hashlib.sha256(data).hexdigest()


def sha256_file(path):
    value = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            value.update(block)
    return value.hexdigest()


def source_manifest(source_root, variant, config):
    manifest = ET.parse(Path(source_root) / 'android/AndroidManifest.xml').getroot()
    record = config['variants'][variant]
    version = manifest.get(ANDROID + 'versionName', '')
    try:
        code = int(manifest.get(ANDROID + 'versionCode', ''))
    except ValueError:
        raise ValueError('source versionCode must be an integer') from None
    if manifest.get('package') != record['package_name']:
        raise ValueError('source package does not match the selected variant')
    if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?', version):
        raise ValueError('source versionName is not a safe semantic version')
    if code < config['minimum_version_code']:
        raise ValueError('source versionCode is older than the supported release baseline')
    sdk = manifest.find('uses-sdk')
    if sdk is None or sdk.get(ANDROID + 'minSdkVersion') != str(config['min_sdk']):
        raise ValueError('source minSdkVersion must match the supported SDK baseline')
    application = manifest.find('application')
    if application is None or any(application.get(ANDROID + name) != 'false' for name in ('allowBackup', 'usesCleartextTraffic')):
        raise ValueError('source must explicitly disable backup and global cleartext traffic')
    return {'package_name': record['package_name'], 'version': version, 'version_code': code}


def source_commit(source_root):
    result = subprocess.run(['git', '-c', 'safe.directory=' + Path(source_root).resolve().as_posix(),
                             'rev-parse', 'HEAD'], cwd=source_root, capture_output=True, timeout=30)
    commit = result.stdout.decode('ascii', errors='replace').strip()
    if result.returncode or not re.fullmatch(r'[0-9a-f]{40}', commit):
        raise ValueError('source checkout does not have a fixed Git commit')
    return commit


def run_tool(command):
    try:
        result = subprocess.run([str(arg) for arg in command], capture_output=True, text=True,
                                encoding='utf-8', errors='replace', timeout=120)
    except (OSError, subprocess.TimeoutExpired):
        raise ValueError('Android inspection tool failed or timed out; output withheld') from None
    if result.returncode:
        raise ValueError('Android inspection tool rejected the APK; output withheld')
    return result.stdout


def discover_tools(aapt=None, apksigner=None, java=None):
    sdk = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
    builds = [] if not sdk else list((Path(sdk) / 'build-tools').glob('*'))
    builds.sort(key=lambda p: tuple(int(n) for n in re.findall(r'\d+', p.name)), reverse=True)
    if aapt is None:
        candidates = [folder / name for folder in builds for name in ('aapt', 'aapt.exe')]
        aapt = next((p for p in candidates if p.is_file()), None) or shutil.which('aapt')
    if not aapt or not Path(aapt).is_file():
        raise ValueError('aapt is unavailable; set ANDROID_HOME or provide --aapt')
    if apksigner is None:
        folders = [Path(aapt).parent] + builds
        candidates = [folder / 'lib/apksigner.jar' for folder in folders]
        apksigner = next((p for p in candidates if p.is_file()), None) or shutil.which('apksigner')
    if not apksigner or not Path(apksigner).is_file():
        raise ValueError('apksigner is unavailable; provide --apksigner')
    if Path(apksigner).suffix.lower() == '.jar':
        if java is None:
            java_home = os.environ.get('JAVA_HOME')
            candidates = [] if not java_home else [Path(java_home) / 'bin/java', Path(java_home) / 'bin/java.exe']
            java = next((p for p in candidates if p.is_file()), None) or shutil.which('java')
        if not java or not Path(java).is_file():
            raise ValueError('Java is unavailable for apksigner; provide --java')
    return Path(aapt), Path(apksigner), java


def signer_fingerprints(apk, apksigner, java=None):
    command = [java, '-jar', apksigner] if Path(apksigner).suffix.lower() == '.jar' else [apksigner]
    output = run_tool(command + ['verify', '--verbose', '--print-certs', apk])
    values = re.findall(r'^Signer #\d+ certificate SHA-256 digest:\s*([0-9a-fA-F]{64})\s*$', output, re.MULTILINE)
    if len(values) != 1:
        raise ValueError('APK must have exactly one verified signing certificate')
    return [value.upper() for value in values]


def binary_true(xmltree, name):
    return bool(re.search(r'android:' + re.escape(name) + r'\([^\n]*=\(type 0x12\)0x(?:ffffffff|1)\b', xmltree))


def binary_false(xmltree, name):
    return bool(re.search(r'android:' + re.escape(name) + r'\([^\n]*=\(type 0x12\)0x0\b', xmltree))


def verify_manifest(badging, xmltree, permissions, expected, variant, build_type, config):
    package = expected['package_name'] + ('.ocrtest' if build_type == 'debug' else '')
    match = re.search(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", badging, re.MULTILINE)
    if not match or match.groups() != (package, str(expected['version_code']), expected['version']):
        raise ValueError('APK package/version does not match the selected source and build role')
    min_sdk = re.search(r"^sdkVersion:'([^']+)'", badging, re.MULTILINE)
    if not min_sdk or min_sdk.group(1) != str(config['min_sdk']):
        raise ValueError('APK minSdkVersion does not match the supported SDK baseline')
    debuggable = 'application-debuggable' in badging or binary_true(xmltree, 'debuggable')
    if debuggable != (build_type == 'debug'):
        raise ValueError('APK debuggable flag does not match its build role')
    if binary_true(xmltree, 'testOnly') or re.search(r'^\s*E: instrumentation\b', xmltree, re.MULTILINE):
        raise ValueError('test-only or instrumentation APKs are forbidden')
    if any(binary_true(xmltree, name) for name in ('allowBackup', 'usesCleartextTraffic')) or not all(binary_false(xmltree, name) for name in ('allowBackup', 'usesCleartextTraffic')):
        raise ValueError('APK must explicitly disable backup and global cleartext traffic')
    actual = set(re.findall(r"uses-permission: name='([^']+)'", permissions))
    if ('android.permission.INTERNET' in actual) != config['variants'][variant]['internet']:
        raise ValueError('APK INTERNET permission does not match the offline/shared role')
    if any(marker.decode('ascii') in xmltree for marker in FORBIDDEN_MARKERS):
        raise ValueError('APK manifest contains a test fixture or hook')
    return package, debuggable, sorted(actual)


def unsafe_member(name):
    path = PurePosixPath(name)
    return (path.is_absolute() or '..' in path.parts or '\\' in name or ':' in name
            or any(part.lower() in {'fixtures', 'fixture', 'private-test-images', 'privateimages', 'private-images'} for part in path.parts)
            or any(marker in name.lower() for marker in PRIVATE_NAMES)
            or path.suffix.lower() in PRIVATE_SUFFIXES)


def source_assets(source_root):
    assets = {}
    web_count = 0
    for tree in ('web', 'android/assets'):
        root = Path(source_root) / tree
        current = {p.relative_to(root).as_posix(): p for p in root.rglob('*') if p.is_file()}
        if tree == 'web':
            if not current or 'app.js' not in current:
                raise ValueError('source WebView assets are missing')
            web_count = len(current)
        if set(current) & set(assets):
            raise ValueError('source asset filenames conflict between controlled directories')
        if any(('assets/' + name).startswith(MODEL_PREFIX) or 'assets/' + name in PROFILE_ASSETS for name in current):
            raise ValueError('source assets overlap generated OCR or profile assets')
        assets.update(current)
    return assets, web_count


def verify_contents(apk, source_root, build_type, config):
    source, _web_count = source_assets(source_root)
    for tree in ('web', 'android/assets', 'android/src'):
        for path in (Path(source_root) / tree).rglob('*'):
            if path.is_file() and any(marker in path.read_bytes() for marker in FORBIDDEN_MARKERS):
                raise ValueError('production source contains a test fixture or hook')
    with zipfile.ZipFile(apk) as archive:
        names = [info.filename for info in archive.infolist()]
        if len(names) != len(set(names)):
            raise ValueError('APK contains duplicate ZIP members')
        members = {info.filename: info for info in archive.infolist() if not info.is_dir()}
        if any(unsafe_member(name) for name in names):
            raise ValueError('APK contains a private/test, credential, database or unsafe member')
        assets = {name for name in members if name.startswith('assets/')}
        models = {name for name in assets if name.startswith(MODEL_PREFIX)}
        if models != set(config['ocr_models']) or any(members[name].file_size == 0 for name in models):
            raise ValueError('APK must contain the exact 25 nonempty bundled OCR model files')
        expected_assets = {'assets/' + name for name in source}
        if assets - models - PROFILE_ASSETS != expected_assets:
            raise ValueError('APK controlled source asset set differs from source')
        for name, path in source.items():
            if archive.read('assets/' + name) != path.read_bytes():
                raise ValueError('APK controlled source asset bytes differ from source')
        libraries = {'lib/' + abi + '/libmlkit_google_ocr_pipeline.so' for abi in config['ocr_abis']}
        if not libraries.issubset(members) or any(members[name].file_size == 0 for name in libraries):
            raise ValueError('APK lacks nonempty OCR native libraries for all four ABIs')
        dex_names = [name for name in members if re.fullmatch(r'classes(?:\d+)?\.dex', name)]
        if not dex_names:
            raise ValueError('APK has no application DEX')
        for name in dex_names + sorted(assets):
            contents = archive.read(name)
            if any(marker in contents for marker in FORBIDDEN_MARKERS):
                raise ValueError('APK code/assets contain a test fixture or hook')
            debug_identities = [entry['package_name'] + '.ocrtest' for entry in config['variants'].values()]
            debug_markers = [identity.encode('ascii') for value in debug_identities for identity in (value, value.replace('.', '/'))]
            if build_type == 'release' and any(marker in contents for marker in debug_markers):
                raise ValueError('release APK contains a debug application identity')
    return len(source), len(models), len(libraries)


def verify_apk(source_root, apk, variant, build_type, aapt, apksigner, java=None, config=None):
    config = config or load_config()
    expected = source_manifest(source_root, variant, config)
    commit = source_commit(source_root)
    badging = run_tool([aapt, 'dump', 'badging', apk])
    xmltree = run_tool([aapt, 'dump', 'xmltree', apk, 'AndroidManifest.xml'])
    permissions = run_tool([aapt, 'dump', 'permissions', apk])
    package, debuggable, actual_permissions = verify_manifest(badging, xmltree, permissions, expected, variant, build_type, config)
    fingerprints = signer_fingerprints(apk, apksigner, java)
    historical = {entry['release_certificate_sha256'] for entry in config['variants'].values()}
    if build_type == 'release' and fingerprints != [config['variants'][variant]['release_certificate_sha256']]:
        raise ValueError('release signing certificate does not match the historical variant certificate')
    if build_type == 'debug' and fingerprints[0] in historical:
        raise ValueError('debug APK must not use a production signing certificate')
    asset_count, model_count, abi_count = verify_contents(apk, source_root, build_type, config)
    return {'schema_version': 1, 'status': 'pass', 'variant': variant, 'build_type': build_type,
            'package_name': package, 'version': expected['version'], 'version_code': expected['version_code'],
            'apk_sha256': sha256_file(apk), 'certificate_sha256': fingerprints[0], 'source_commit': commit,
            'debuggable': debuggable, 'test_only': False, 'min_sdk': config['min_sdk'],
            'permissions': actual_permissions, 'web_files_verified': source_assets(source_root)[1],
            'asset_files_verified': asset_count,
            'ocr_models_verified': model_count, 'ocr_abis_verified': abi_count,
            'scope': 'Manifest, signature, bundled OCR, exact web/android source assets and known test/private markers; native byte reproducibility and device behavior are not asserted.'}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-root', type=Path, required=True)
    parser.add_argument('--apk', type=Path, required=True)
    parser.add_argument('--variant', choices=tuple(load_config()['variants']), required=True)
    parser.add_argument('--build-type', choices=('debug', 'release'), required=True)
    parser.add_argument('--aapt', type=Path)
    parser.add_argument('--apksigner', type=Path)
    parser.add_argument('--java', type=Path)
    parser.add_argument('--output-json', type=Path)
    args = parser.parse_args(argv)
    try:
        aapt, apksigner, java = discover_tools(args.aapt, args.apksigner, args.java)
        result = verify_apk(args.source_root, args.apk, args.variant, args.build_type, aapt, apksigner, java)
    except ValueError as error:
        result = {'schema_version': 1, 'status': 'fail', 'variant': args.variant,
                  'build_type': args.build_type, 'error': str(error)}
    except (OSError, KeyError, zipfile.BadZipFile, ET.ParseError, subprocess.TimeoutExpired):
        result = {'schema_version': 1, 'status': 'fail', 'variant': args.variant,
                  'build_type': args.build_type, 'error': 'APK verification failed; inspect the selected source, build role, Android tools and safe verification checks.'}
        # Deliberately omit raw exceptions: they can contain private paths or tool output.
    encoded = json.dumps(result, indent=2, sort_keys=True) + '\n'
    if args.output_json:
        args.output_json.parent.mkdir(parents=True, exist_ok=True)
        args.output_json.write_text(encoded, encoding='utf-8')
    print(encoded, end='')
    return 0 if result['status'] == 'pass' else 1


if __name__ == '__main__':
    sys.exit(main())
