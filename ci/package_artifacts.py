"""Prepare Actions artifacts locally. This tool never uploads or creates a Release."""
import argparse
import io
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

from verify_apk import ANDROID, FORBIDDEN_MARKERS, load_config, sha256_file, source_manifest

BLOCKED_DIRS = {'.git', '.gradle', 'build', 'dist', 'node_modules', '__pycache__', '.idea', '.vscode',
                'private-test-images', 'privateimages', 'private-images', 'payment-reliability-qa',
                'fixture-target', 'analysis'}
BLOCKED_SUFFIXES = {'.apk', '.aab', '.dex', '.class', '.jar', '.zip', '.7z', '.rar', '.db', '.sqlite',
                    '.sqlite3', '.keystore', '.jks', '.p12', '.pfx', '.pem', '.key', '.log', '.pyc'}
SECRET_PATTERNS = (
    re.compile(rb'-----BEGIN (?:RSA |EC |DSA |OPENSSH |ENCRYPTED )?PRIVATE KEY-----'),
    re.compile(rb'\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{30,}\b'),
    re.compile(rb'\bgithub_pat_[A-Za-z0-9_]{40,}\b'),
    re.compile(rb'\bAKIA[0-9A-Z]{16}\b'),
)
PUBLIC_IMAGES = {'docs/images/android-preview.png': 'fae204050f57c1d6ad27305bef29d84ecf8ea7591edff347ee2a2585e6625019'}
IMAGE_SUFFIXES = {'.png', '.jpg', '.jpeg', '.webp', '.gif', '.bmp', '.heic', '.tiff'}


def git(repo, *args):
    result = subprocess.run(['git', '-c', 'safe.directory=' + Path(repo).resolve().as_posix(), *args],
                            cwd=repo, capture_output=True, timeout=120)
    if result.returncode:
        raise ValueError('Git source inspection failed; output withheld')
    return result.stdout


def excluded_source(name):
    path = PurePosixPath(name)
    if path.is_absolute() or '..' in path.parts or '\\' in name or ':' in name:
        raise ValueError('unsafe path in committed source archive')
    lower_parts = {part.lower() for part in path.parts}
    if lower_parts & BLOCKED_DIRS or path.suffix.lower() in BLOCKED_SUFFIXES:
        return True
    basename = path.name.lower()
    if basename in {'agents.md', 'local.properties', 'local.config.ps1', 'credentials.json', 'token.txt'}:
        return True
    if basename.startswith('.env') and basename != '.env.example':
        return True
    if any(marker in name.lower() for marker in ('paymentfixture', 'receipt1.', 'receipt2.', 'receipt3.', 'receipt4.')):
        return True
    return False


def archive_source(repo, commit):
    original = git(repo, 'archive', '--format=zip', commit)
    output = io.BytesIO()
    included = set()
    excluded = 0
    with zipfile.ZipFile(io.BytesIO(original)) as archive, zipfile.ZipFile(output, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as clean:
        clean.comment = commit.encode('ascii')
        for info in archive.infolist():
            name = info.filename
            if info.is_dir():
                continue
            if excluded_source(name):
                excluded += 1
                continue
            if ((info.external_attr >> 16) & 0o170000) not in (0, 0o100000):
                raise ValueError('non-regular tracked source is forbidden in artifacts')
            data = archive.read(info)
            if any(pattern.search(data) for pattern in SECRET_PATTERNS):
                raise ValueError('possible credential in committed source; content withheld')
            if PurePosixPath(name).suffix.lower() in IMAGE_SUFFIXES and hashlib.sha256(data).hexdigest() != PUBLIC_IMAGES.get(name):
                raise ValueError('unapproved image in committed source; content withheld')
            if name.startswith(('android/src/', 'android/assets/', 'web/')) and any(marker in data for marker in FORBIDDEN_MARKERS):
                raise ValueError('production source contains a test fixture or hook')
            clean.writestr(info, data)
            included.add(name)
    required = {'README.md', 'CHANGELOG.md', 'build.gradle', 'android/AndroidManifest.xml', 'web/app.js'}
    if not required.issubset(included):
        raise ValueError('source archive lacks required project source')
    return output.getvalue(), {'included_files': len(included), 'excluded_files': excluded}


def artifact_names(variant, version, build_type):
    role = '-debug' if build_type == 'debug' else ''
    return (f'plain-ledger-{variant}-{version}{role}.apk',
            f'plain-ledger-{variant}-source-{version}{role}.zip')


def prepare_variant(source_root, apk, variant, build_type, output_dir, verification_json, commit=None):
    config = load_config()
    expected = source_manifest(source_root, variant, config)
    record = json.loads(Path(verification_json).read_text(encoding='utf-8'))
    expected_package = expected['package_name'] + ('.ocrtest' if build_type == 'debug' else '')
    required = {'schema_version': 1, 'status': 'pass', 'variant': variant, 'build_type': build_type,
                'package_name': expected_package, 'version': expected['version'], 'version_code': expected['version_code'],
                'debuggable': build_type == 'debug', 'test_only': False, 'min_sdk': config['min_sdk'],
                'ocr_models_verified': len(config['ocr_models']), 'ocr_abis_verified': len(config['ocr_abis'])}
    if any(record.get(key) != value for key, value in required.items()):
        raise ValueError('verification report does not match the requested artifact role')
    actual_hash = sha256_file(apk)
    if record.get('apk_sha256') != actual_hash:
        raise ValueError('APK bytes changed after verification')
    certificate = record.get('certificate_sha256', '')
    if not re.fullmatch(r'[0-9A-F]{64}', certificate):
        raise ValueError('verification report lacks a certificate fingerprint')
    if build_type == 'release' and certificate != config['variants'][variant]['release_certificate_sha256']:
        raise ValueError('release report does not have the historical signing certificate')
    if build_type == 'debug' and certificate in {r['release_certificate_sha256'] for r in config['variants'].values()}:
        raise ValueError('debug report uses a production signing certificate')
    head = git(source_root, 'rev-parse', 'HEAD').decode('ascii').strip()
    resolved = git(source_root, 'rev-parse', '--verify', (commit or 'HEAD') + '^{commit}').decode('ascii').strip()
    if not re.fullmatch(r'[0-9a-f]{40}', resolved) or resolved != head or record.get('source_commit') != resolved:
        raise ValueError('artifact source must be the fixed checked-out HEAD commit')
    # Ignored build outputs and the temporary signing symlink are intentionally irrelevant.
    if git(source_root, 'diff', '--name-only', resolved, '--', 'android', 'web', 'build.gradle', 'settings.gradle', 'gradle.properties').strip():
        raise ValueError('production source changed after the fixed source commit')
    if git(source_root, 'ls-files', '--others', '--', 'android/src', 'android/res', 'android/assets', 'web', 'android/AndroidManifest.xml', 'build.gradle', 'settings.gradle', 'gradle.properties').strip():
        raise ValueError('uncommitted production files cannot be included in an artifact')
    committed_manifest = ET.fromstring(git(source_root, 'show', resolved + ':android/AndroidManifest.xml'))
    if (committed_manifest.get('package'), committed_manifest.get(ANDROID + 'versionName'), committed_manifest.get(ANDROID + 'versionCode')) != (expected['package_name'], expected['version'], str(expected['version_code'])):
        raise ValueError('committed source manifest differs from the verified source')
    source_zip, archive_report = archive_source(source_root, resolved)
    if git(source_root, 'rev-parse', 'HEAD').decode('ascii').strip() != resolved:
        raise ValueError('source HEAD changed during packaging')
    output_dir = Path(output_dir)
    if output_dir.exists() and any(output_dir.iterdir()):
        raise ValueError('variant output directory must be empty')
    output_dir.mkdir(parents=True, exist_ok=True)
    apk_name, zip_name = artifact_names(variant, expected['version'], build_type)
    shutil.copyfile(apk, output_dir / apk_name)
    if sha256_file(output_dir / apk_name) != actual_hash:
        raise ValueError('APK bytes changed during packaging')
    (output_dir / zip_name).write_bytes(source_zip)
    metadata = {'schema_version': 1, 'variant': variant, 'build_type': build_type,
                'version': expected['version'], 'version_code': expected['version_code'],
                'source_commit': resolved, 'source_branch': config['variants'][variant]['branch'],
                'package_name': expected_package, 'certificate_sha256': certificate,
                'archive': archive_report,
                'files': [{'name': name, 'sha256': sha256_file(output_dir / name), 'size': (output_dir / name).stat().st_size}
                          for name in (apk_name, zip_name)]}
    (output_dir / 'metadata.json').write_text(json.dumps(metadata, indent=2, sort_keys=True) + '\n', encoding='utf-8')
    return {'status': 'packaged', 'variant': variant, 'build_type': build_type, 'version': expected['version'], 'files': 3}


def aggregate(input_dir, output_dir, variants, build_type, version=None):
    config = load_config()
    selected = list(config['variants']) if variants == 'all' else [variants]
    input_dir, output_dir = Path(input_dir).resolve(), Path(output_dir).resolve()
    if input_dir == output_dir or input_dir in output_dir.parents:
        raise ValueError('aggregate output must be separate from the input directory')
    if not input_dir.is_dir():
        raise ValueError('aggregate input directory is missing')
    manifests = list(input_dir.rglob('metadata.json'))
    if len(manifests) != len(selected):
        raise ValueError('aggregate requires exactly one metadata record per selected variant')
    records = {}
    payloads = []
    versions, codes = set(), set()
    allowed = set()
    for manifest in manifests:
        record = json.loads(manifest.read_text(encoding='utf-8'))
        variant = record.get('variant')
        if variant not in selected or variant in records or record.get('schema_version') != 1 or record.get('build_type') != build_type:
            raise ValueError('aggregate has a duplicate, unexpected or mismatched variant')
        current_version = record.get('version', '')
        if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?', current_version):
            raise ValueError('aggregate has an unsafe version')
        if not isinstance(record.get('version_code'), int) or record['version_code'] < config['minimum_version_code']:
            raise ValueError('aggregate has an obsolete version code')
        expected_names = artifact_names(variant, current_version, build_type)
        files = record.get('files', [])
        if len(files) != 2 or {item.get('name') for item in files} != set(expected_names):
            raise ValueError('aggregate must have exactly one APK and one source archive per variant')
        role_package = config['variants'][variant]['package_name'] + ('.ocrtest' if build_type == 'debug' else '')
        if record.get('package_name') != role_package or not re.fullmatch(r'[0-9a-f]{40}', record.get('source_commit', '')):
            raise ValueError('aggregate metadata has an invalid source or package identity')
        if build_type == 'release' and record.get('certificate_sha256') != config['variants'][variant]['release_certificate_sha256']:
            raise ValueError('aggregate release certificate does not match historical signing')
        if build_type == 'debug' and (not re.fullmatch(r'[0-9A-F]{64}', record.get('certificate_sha256', '')) or record['certificate_sha256'] in {v['release_certificate_sha256'] for v in config['variants'].values()}):
            raise ValueError('aggregate debug certificate has an invalid role')
        for item in files:
            path = manifest.parent / item['name']
            if path.is_symlink() or not path.is_file() or item.get('size') != path.stat().st_size or item.get('sha256') != sha256_file(path):
                raise ValueError('aggregate payload is missing or its hash/size changed')
            payloads.append(path)
            allowed.add(path.resolve())
        allowed.add(manifest.resolve())
        records[variant] = record
        versions.add(current_version)
        codes.add(record['version_code'])
    if len(versions) != 1 or len(codes) != 1 or (version and versions != {version}):
        raise ValueError('aggregate variants must share the requested source version and version code')
    actual = {p.resolve() for p in input_dir.rglob('*') if p.is_file()}
    if actual != allowed or any(p.is_symlink() for p in input_dir.rglob('*')):
        raise ValueError('aggregate input contains unexpected files or symbolic links')
    if output_dir.exists() and any(output_dir.iterdir()):
        raise ValueError('aggregate output directory must be empty')
    output_dir.mkdir(parents=True, exist_ok=True)
    for path in payloads:
        shutil.copyfile(path, output_dir / path.name)
    final_version = next(iter(versions))
    role = '-debug' if build_type == 'debug' else ''
    sums_name = f'SHA256SUMS-{final_version}{role}.txt'
    sums = ''.join(f'{sha256_file(output_dir / p.name)}  {p.name}\n' for p in sorted(payloads, key=lambda p: p.name))
    (output_dir / sums_name).write_bytes(sums.encode('ascii'))
    return {'status': 'aggregated', 'build_type': build_type, 'version': final_version,
            'variants': selected, 'files': len(payloads) + 1}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    variant_parser = commands.add_parser('variant', help='write one verified APK, clean source ZIP and metadata')
    variant_parser.add_argument('--source-root', type=Path, required=True)
    variant_parser.add_argument('--apk', type=Path, required=True)
    variant_parser.add_argument('--variant', choices=tuple(load_config()['variants']), required=True)
    variant_parser.add_argument('--build-type', choices=('debug', 'release'), required=True)
    variant_parser.add_argument('--output-dir', type=Path, required=True)
    variant_parser.add_argument('--verification-json', type=Path, required=True)
    variant_parser.add_argument('--commit')
    aggregate_parser = commands.add_parser('aggregate', help='write only the final 9 or 3 Actions payloads')
    aggregate_parser.add_argument('--input-dir', type=Path, required=True)
    aggregate_parser.add_argument('--output-dir', type=Path, required=True)
    aggregate_parser.add_argument('--variants', choices=('all', *load_config()['variants']), required=True)
    aggregate_parser.add_argument('--build-type', choices=('debug', 'release'), required=True)
    aggregate_parser.add_argument('--version')
    args = parser.parse_args(argv)
    try:
        if args.command == 'variant':
            result = prepare_variant(args.source_root, args.apk, args.variant, args.build_type, args.output_dir, args.verification_json, args.commit)
        else:
            result = aggregate(args.input_dir, args.output_dir, args.variants, args.build_type, args.version)
    except ValueError as error:
        print(json.dumps({'status': 'fail', 'error': str(error)}))
        return 1
    except (OSError, KeyError, TypeError, zipfile.BadZipFile, ET.ParseError, subprocess.TimeoutExpired):
        print(json.dumps({'status': 'fail', 'error': 'Artifact packaging rejected the source, verification report or payload; private details withheld.'}))
        return 1
    print(json.dumps(result, indent=2, sort_keys=True))
    return 0


if __name__ == '__main__':
    sys.exit(main())
