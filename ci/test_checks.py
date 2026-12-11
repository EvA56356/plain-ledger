"""Check Java suite discovery so newly added payment tests run in CI."""
from pathlib import Path
import tempfile
import unittest

from run_checks import java_tests


class JavaDiscoveryTests(unittest.TestCase):
    def test_discovers_packaged_and_new_test_suites_with_support_sources(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            tests = root / 'test'
            tests.mkdir()
            (tests / 'PaymentTest.java').write_text('public static void main(String[] args) {}')
            nested = tests / 'nested'
            nested.mkdir()
            (nested / 'RulesTest.java').write_text(
                'package cn.plainledger;\n public static void main (String... args) {}')
            (nested / 'TestHelper.java').write_text('class TestHelper {}')
            android = root / 'android/test'
            android.mkdir(parents=True)
            (android / 'DeviceTest.java').write_text('public static void main(String[] args) {}')
            sources, mains = java_tests(root)
            self.assertEqual(3, len(sources))
            self.assertCountEqual(['PaymentTest', 'cn.plainledger.RulesTest'], mains)

    def test_missing_executable_suite_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaises(ValueError):
                java_tests(Path(directory))


if __name__ == '__main__':
    unittest.main()
