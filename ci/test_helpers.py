"""Synthetic APK and artifact guard tests; no device, secrets or Android SDK required."""
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import package_artifacts as package
import verify_apk as verify

CONFIG = verify.load_config()
COMMIT = 'a' * 40
DEBUG_CERT = 'B' * 64
SAFE_FLAGS = 'A: android:allowBackup(0x1)=(type 0x12)0x0\nA: android:usesCleartextTraffic(0x2)=(type 0x12)0x0'


def apk_members():
    files = {'assets/app.js': b'window.app = true;', 'classes.dex': b'dex\n035\0synthetic application'}
    files.update({name: b'nonempty bundled model' for name in CONFIG['ocr_models']})
    files.update({'lib/' + abi + '/libmlkit_google_ocr_pipeline.so': b'ELF synthetic' for abi in CONFIG['ocr_abis']})
    return files


def write_zip(path, files):
    with zipfile.ZipFile(path, 'w') as archive:
        for name, value in files.items():
            archive.writestr(name, value)


def zip_bytes(files):
    stream = io.BytesIO()
    write_zip(stream, files)
    return stream.getvalue()


def manifest_text(variant='green', code=17):
    return ('<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="' +
            CONFIG['variants'][variant]['package_name'] + '" android:versionName="1.4.2" android:versionCode="' + str(code) +
            '"><uses-sdk android:minSdkVersion="26"/><application android:allowBackup="false" android:usesCleartextTraffic="false"/></manifest>')


class ApkTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / 'android/src').mkdir(parents=True)
        (self.root / 'android/AndroidManifest.xml').write_text(manifest_text(), encoding='utf-8')
        (self.root / 'web').mkdir()
        (self.root / 'web/app.js').write_bytes(apk_members()['assets/app.js'])
        self.apk = self.root / 'synthetic.apk'
        write_zip(self.apk, apk_members())

    def verify_contents(self, files=None):
        if files is not None:
            write_zip(self.apk, files)
        return verify.verify_contents(self.apk, self.root, 'release', CONFIG)

    def test_exact_25_models_four_abis_and_web_bytes(self):
        self.assertEqual((1, 25, 4), self.verify_contents())

    def test_optional_android_assets_require_exact_bytes_and_members(self):
        rule = self.root / 'android/assets/auto_bill_rules.json'
        rule.parent.mkdir(parents=True)
        rule.write_bytes(b'{"version":1,"rules":[]}')
        files = apk_members()
        files['assets/auto_bill_rules.json'] = rule.read_bytes()
        self.assertEqual((2, 25, 4), self.verify_contents(files))
        files['assets/auto_bill_rules.json'] = b'{"version":2}'
        with self.assertRaisesRegex(ValueError, 'asset bytes'):
            self.verify_contents(files)
        del files['assets/auto_bill_rules.json']
        with self.assertRaisesRegex(ValueError, 'asset set'):
            self.verify_contents(files)

    def test_controlled_asset_filename_collision_rejected_even_if_identical(self):
        other = self.root / 'android/assets/app.js'
        other.parent.mkdir(parents=True)
        other.write_bytes((self.root / 'web/app.js').read_bytes())
        with self.assertRaisesRegex(ValueError, 'filenames conflict'):
            self.verify_contents()

    def test_optional_assets_do_not_relax_private_fixture_or_hook_checks(self):
        root = self.root / 'android/assets'
        root.mkdir(parents=True)
        rule = root / 'auto_bill_rules.json'
        rule.write_bytes(b'__fixture')
        files = apk_members()
        files['assets/auto_bill_rules.json'] = rule.read_bytes()
        with self.assertRaisesRegex(ValueError, 'production source'):
            self.verify_contents(files)
        rule.unlink()
        for name in ('fixtures/example.txt', 'privateimages/screenshot.png', 'user.db'):
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b'sensitive')
            files = apk_members()
            files['assets/' + name] = path.read_bytes()
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'private/test'):
                self.verify_contents(files)
            path.unlink()

    def test_optional_assets_cannot_override_generated_ocr_or_profiles(self):
        reserved = self.root / 'android/assets/dexopt/baseline.prof'
        reserved.parent.mkdir(parents=True)
        reserved.write_bytes(b'replacement')
        with self.assertRaisesRegex(ValueError, 'overlap generated'):
            self.verify_contents()

    def test_missing_empty_and_extra_model_rejected(self):
        for mode in ('missing', 'empty', 'extra'):
            files = apk_members()
            if mode == 'missing':
                del files[CONFIG['ocr_models'][0]]
            elif mode == 'empty':
                files[CONFIG['ocr_models'][0]] = b''
            else:
                files[verify.MODEL_PREFIX + 'extra-model'] = b'x'
            with self.subTest(mode=mode), self.assertRaisesRegex(ValueError, '25 nonempty'):
                self.verify_contents(files)

    def test_missing_or_empty_abi_rejected(self):
        for mode in ('missing', 'empty'):
            files = apk_members()
            name = 'lib/x86/libmlkit_google_ocr_pipeline.so'
            if mode == 'missing':
                del files[name]
            else:
                files[name] = b''
            with self.subTest(mode=mode), self.assertRaisesRegex(ValueError, 'four ABIs'):
                self.verify_contents(files)

    def test_mismatched_web_bytes_and_extra_asset_rejected(self):
        files = apk_members()
        files['assets/app.js'] = b'changed'
        with self.assertRaisesRegex(ValueError, 'asset bytes'):
            self.verify_contents(files)
        files = apk_members()
        files['assets/extra.html'] = b'private'
        with self.assertRaisesRegex(ValueError, 'asset set'):
            self.verify_contents(files)

    def test_private_database_key_fixture_and_traversal_rejected(self):
        for name in ('assets/user.db', 'assets/signing.jks', 'privateimages/p.png', 'fixtures/a.txt', '../escape'):
            files = apk_members()
            files[name] = b'sensitive'
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'private/test'):
                self.verify_contents(files)

    def test_duplicate_zip_member_rejected(self):
        with zipfile.ZipFile(self.apk, 'a') as archive:
            with self.assertWarns(UserWarning):
                archive.writestr('classes.dex', b'duplicate')
        with self.assertRaisesRegex(ValueError, 'duplicate'):
            self.verify_contents()

    def test_compiled_fixture_marker_rejected(self):
        files = apk_members()
        files['classes.dex'] += b'__fixture'
        with self.assertRaisesRegex(ValueError, 'test fixture'):
            self.verify_contents(files)

    def test_production_source_hook_rejected(self):
        (self.root / 'android/src/Bad.java').write_bytes(b'injectPayment')
        with self.assertRaisesRegex(ValueError, 'production source'):
            self.verify_contents()

    def test_version_17_rebuild_allowed_16_rejected(self):
        self.assertEqual(17, verify.source_manifest(self.root, 'green', CONFIG)['version_code'])
        (self.root / 'android/AndroidManifest.xml').write_text(manifest_text(code=16), encoding='utf-8')
        with self.assertRaisesRegex(ValueError, 'baseline'):
            verify.source_manifest(self.root, 'green', CONFIG)

    def manifest_check(self, variant='green', role='release', package_name=None, flags='', permission=None, sdk=26):
        expected = {'package_name': CONFIG['variants'][variant]['package_name'], 'version': '1.4.2', 'version_code': 17}
        package_name = package_name or expected['package_name'] + ('.ocrtest' if role == 'debug' else '')
        badge = "package: name='%s' versionCode='17' versionName='1.4.2'\nsdkVersion:'%s'\n%s" % (package_name, sdk, flags)
        permission = permission if permission is not None else "uses-permission: name='android.permission.ACCESS_NETWORK_STATE'"
        xml = SAFE_FLAGS + '\n' + flags
        return verify.verify_manifest(badge, xml, permission, expected, variant, role, CONFIG)

    def test_network_state_permission_does_not_imply_internet(self):
        self.assertEqual('cn.plainledger', self.manifest_check()[0])

    def test_offline_internet_and_shared_missing_internet_rejected(self):
        with self.assertRaisesRegex(ValueError, 'INTERNET'):
            self.manifest_check(permission="uses-permission: name='android.permission.INTERNET'")
        with self.assertRaisesRegex(ValueError, 'INTERNET'):
            self.manifest_check(variant='shared')
        self.assertEqual('cn.plainledger.shared', self.manifest_check(variant='shared', permission="uses-permission: name='android.permission.INTERNET'")[0])

    def test_debug_role_and_testonly_flags(self):
        self.assertTrue(self.manifest_check(role='debug', flags='application-debuggable')[1])
        for role, flags in [('release', 'application-debuggable'), ('debug', ''), ('release', 'A: android:testOnly(0x01010272)=(type 0x12)0xffffffff')]:
            with self.subTest(role=role, flags=flags), self.assertRaises(ValueError):
                self.manifest_check(role=role, flags=flags)
        with self.assertRaisesRegex(ValueError, 'package/version'):
            self.manifest_check(role='debug', package_name='cn.plainledger', flags='application-debuggable')
        with self.assertRaisesRegex(ValueError, 'SDK'):
            self.manifest_check(sdk=25)

    @patch.object(verify, 'source_commit', return_value=COMMIT)
    @patch.object(verify, 'run_tool')
    @patch.object(verify, 'signer_fingerprints')
    def test_valid_and_wrong_historical_certificate(self, signer, tool, _commit):
        badge = "package: name='cn.plainledger' versionCode='17' versionName='1.4.2'\nsdkVersion:'26'"
        tool.side_effect = [badge, SAFE_FLAGS, '']
        signer.return_value = [CONFIG['variants']['green']['release_certificate_sha256']]
        result = verify.verify_apk(self.root, self.apk, 'green', 'release', 'aapt', 'apksigner')
        self.assertEqual(COMMIT, result['source_commit'])
        self.assertNotIn('window.app', json.dumps(result))
        tool.side_effect = [badge, SAFE_FLAGS, '']
        signer.return_value = [DEBUG_CERT]
        with self.assertRaisesRegex(ValueError, 'historical'):
            verify.verify_apk(self.root, self.apk, 'green', 'release', 'aapt', 'apksigner')

    @patch.object(verify, 'run_tool', side_effect=ValueError('Android inspection tool rejected the APK; output withheld'))
    def test_invalid_signature_rejected(self, _tool):
        with self.assertRaisesRegex(ValueError, 'rejected'):
            verify.signer_fingerprints(self.apk, Path('apksigner'))


class PackagingTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def stage(self, variant, role='release', version='1.4.2', directory=None):
        folder = directory or self.root / 'input' / variant
        folder.mkdir(parents=True)
        names = package.artifact_names(variant, version, role)
        write_zip(folder / names[0], apk_members())
        write_zip(folder / names[1], {'README.md': b'synthetic source'})
        record = {'schema_version': 1, 'variant': variant, 'build_type': role, 'version': version, 'version_code': 17,
                  'source_commit': COMMIT, 'package_name': CONFIG['variants'][variant]['package_name'] + ('.ocrtest' if role == 'debug' else ''),
                  'certificate_sha256': CONFIG['variants'][variant]['release_certificate_sha256'] if role == 'release' else DEBUG_CERT,
                  'files': [{'name': name, 'size': (folder / name).stat().st_size, 'sha256': verify.sha256_file(folder / name)} for name in names]}
        (folder / 'metadata.json').write_text(json.dumps(record), encoding='utf-8')
        return folder, record

    def test_all_nine_and_single_three_artifacts(self):
        for variant in CONFIG['variants']:
            self.stage(variant)
        result = package.aggregate(self.root / 'input', self.root / 'all', 'all', 'release')
        self.assertEqual(9, result['files'])
        self.assertEqual(9, len(list((self.root / 'all').iterdir())))
        self.assertEqual(8, len((self.root / 'all/SHA256SUMS-1.4.2.txt').read_text().splitlines()))
        folder, _ = self.stage('green', role='debug', directory=self.root / 'debug')
        result = package.aggregate(folder, self.root / 'single', 'green', 'debug')
        self.assertEqual(3, result['files'])
        self.assertTrue((self.root / 'single/plain-ledger-green-1.4.2-debug.apk').is_file())
        self.assertTrue((self.root / 'single/plain-ledger-green-source-1.4.2-debug.zip').is_file())
        self.assertFalse((self.root / 'single/metadata.json').exists())

    def test_missing_duplicate_and_extra_variants_rejected(self):
        folder, _ = self.stage('green')
        with self.assertRaisesRegex(ValueError, 'exactly one metadata'):
            package.aggregate(self.root / 'input', self.root / 'missing', 'all', 'release')
        self.stage('green', directory=self.root / 'input/duplicate')
        with self.assertRaisesRegex(ValueError, 'exactly one metadata'):
            package.aggregate(self.root / 'input', self.root / 'duplicate-out', 'green', 'release')

    def test_role_and_tampered_payload_rejected(self):
        folder, record = self.stage('green')
        with self.assertRaisesRegex(ValueError, 'mismatched variant'):
            package.aggregate(folder, self.root / 'wrong-role', 'green', 'debug')
        (folder / record['files'][0]['name']).write_bytes(b'tampered')
        with self.assertRaisesRegex(ValueError, 'hash/size changed'):
            package.aggregate(folder, self.root / 'tampered', 'green', 'release')

    def test_extra_file_and_mixed_versions_rejected(self):
        folder, _ = self.stage('green')
        (folder / 'unverified.apk').write_bytes(b'x')
        with self.assertRaisesRegex(ValueError, 'unexpected files'):
            package.aggregate(folder, self.root / 'extra', 'green', 'release')
        (folder / 'unverified.apk').unlink()
        for variant in ('paper', 'sky', 'shared'):
            self.stage(variant, version='1.4.3' if variant == 'paper' else '1.4.2')
        with self.assertRaisesRegex(ValueError, 'share the requested'):
            package.aggregate(self.root / 'input', self.root / 'mixed', 'all', 'release')


    @patch.object(package, 'archive_source', return_value=(zip_bytes({'README.md': b'source'}), {'included_files': 1, 'excluded_files': 0}))
    @patch.object(package, 'git')
    def test_variant_pins_head_and_rejects_changed_apk_source_or_report(self, git, archive):
        source = self.root / 'source'
        (source / 'android').mkdir(parents=True)
        (source / 'android/AndroidManifest.xml').write_text(manifest_text(), encoding='utf-8')
        apk = source / 'build.apk'
        write_zip(apk, apk_members())
        report = {'schema_version': 1, 'status': 'pass', 'variant': 'green', 'build_type': 'release',
                  'package_name': 'cn.plainledger', 'version': '1.4.2', 'version_code': 17,
                  'debuggable': False, 'test_only': False, 'min_sdk': 26, 'ocr_models_verified': 25,
                  'ocr_abis_verified': 4, 'apk_sha256': verify.sha256_file(apk), 'source_commit': COMMIT,
                  'certificate_sha256': CONFIG['variants']['green']['release_certificate_sha256']}
        report_path = source / 'verification.json'
        report_path.write_text(json.dumps(report), encoding='utf-8')
        dirty = [False]
        untracked = [False]
        def git_result(_repo, *args):
            if args[0] == 'rev-parse':
                return COMMIT.encode() + b'\n'
            if args[0] == 'diff':
                return b'web/app.js' if dirty[0] else b''
            if args[0] == 'ls-files':
                self.assertIn('android/assets', args)
                return b'android/assets/auto_bill_rules.json' if untracked[0] else b''
            if args[0] == 'show':
                return manifest_text().encode()
            self.fail('unexpected Git invocation')
        git.side_effect = git_result
        result = package.prepare_variant(source, apk, 'green', 'release', self.root / 'ready', report_path)
        self.assertEqual(3, result['files'])
        self.assertEqual(3, len(list((self.root / 'ready').iterdir())))
        archive.assert_called_once_with(source, COMMIT)
        metadata = json.loads((self.root / 'ready/metadata.json').read_text())
        self.assertEqual(COMMIT, metadata['source_commit'])
        dirty[0] = True
        with self.assertRaisesRegex(ValueError, 'production source changed'):
            package.prepare_variant(source, apk, 'green', 'release', self.root / 'dirty', report_path)
        dirty[0] = False
        untracked[0] = True
        with self.assertRaisesRegex(ValueError, 'uncommitted production files'):
            package.prepare_variant(source, apk, 'green', 'release', self.root / 'untracked-assets', report_path)
        untracked[0] = False
        report['source_commit'] = 'c' * 40
        report_path.write_text(json.dumps(report), encoding='utf-8')
        with self.assertRaisesRegex(ValueError, 'fixed checked-out HEAD'):
            package.prepare_variant(source, apk, 'green', 'release', self.root / 'wrong-commit', report_path)
        report['source_commit'] = COMMIT
        report_path.write_text(json.dumps(report), encoding='utf-8')
        apk.write_bytes(b'changed after verification')
        with self.assertRaisesRegex(ValueError, 'bytes changed'):
            package.prepare_variant(source, apk, 'green', 'release', self.root / 'wrong-apk', report_path)

    @patch.object(package, 'git')
    def test_clean_git_archive_allows_test_source_excludes_private_payloads(self, git):
        files = {'README.md': b'readme', 'CHANGELOG.md': b'log', 'build.gradle': b'build',
                 'android/AndroidManifest.xml': manifest_text().encode(), 'web/app.js': b'app',
                 'android/test/SyntheticTest.java': b'class SyntheticTest {}', 'ci/test_helpers.py': b'pass',
                 'build/generated.apk': b'not public', 'local-debug.keystore': b'private key',
                 'privateimages/example.png': b'private image', 'data/personal.db': b'personal database',
                 'AGENTS.md': b'local instructions', '.env': b'secret'}
        git.return_value = zip_bytes(files)
        value, report = package.archive_source(self.root, COMMIT)
        with zipfile.ZipFile(io.BytesIO(value)) as archive:
            self.assertEqual(7, len(archive.namelist()))
            self.assertIn('android/test/SyntheticTest.java', archive.namelist())
            self.assertEqual(COMMIT.encode(), archive.comment)
        self.assertEqual(6, report['excluded_files'])
        git.assert_called_once_with(self.root, 'archive', '--format=zip', COMMIT)

    @patch.object(package, 'git')
    def test_source_archive_keeps_rules_and_rejects_rule_fixture_hooks(self, git):
        files = {'README.md': b'readme', 'CHANGELOG.md': b'log', 'build.gradle': b'build',
                 'android/AndroidManifest.xml': manifest_text().encode(), 'web/app.js': b'app',
                 'android/assets/auto_bill_rules.json': b'{"rules":[]}'}
        git.return_value = zip_bytes(files)
        value, _report = package.archive_source(self.root, COMMIT)
        with zipfile.ZipFile(io.BytesIO(value)) as archive:
            self.assertEqual(files['android/assets/auto_bill_rules.json'], archive.read('android/assets/auto_bill_rules.json'))
        files['android/assets/auto_bill_rules.json'] = b'__fixture'
        git.return_value = zip_bytes(files)
        with self.assertRaisesRegex(ValueError, 'production source'):
            package.archive_source(self.root, COMMIT)

    @patch.object(package, 'git')
    def test_committed_credential_or_unapproved_image_rejected(self, git):
        base = {'README.md': b'readme', 'CHANGELOG.md': b'log', 'build.gradle': b'build',
                'android/AndroidManifest.xml': manifest_text().encode(), 'web/app.js': b'app'}
        for name, value in [('secret.txt', b'-----BEGIN ' + b'PRIVATE KEY-----'), ('docs/personal.png', b'image'), ('docs/images/android-preview.png', b'replaced with private image')]:
            git.return_value = zip_bytes({**base, name: value})
            with self.subTest(name=name), self.assertRaises(ValueError):
                package.archive_source(self.root, COMMIT)


if __name__ == '__main__':
    unittest.main()
