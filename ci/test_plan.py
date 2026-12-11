import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('plan_builds', HERE / 'plan_builds.py')
plan = importlib.util.module_from_spec(spec)
spec.loader.exec_module(plan)


class BuildPlanTests(unittest.TestCase):
    def source(self, path, package):
        folder = Path(path) / 'android'
        folder.mkdir()
        (folder / 'AndroidManifest.xml').write_text('<manifest package="' + package + '"/>')

    def test_automatic_uses_actual_event_commit_even_on_feature_branch(self):
        with tempfile.TemporaryDirectory() as directory:
            self.source(directory, 'cn.plainledger.sky')
            value = plan.make_plan('automatic', 'all', 'debug', 'owner/repo',
                                   'refs/heads/feature/change', 'a' * 40, directory)
            self.assertEqual('sky', value['variant'])
            self.assertEqual('a' * 40, value['matrix']['include'][0]['sha'])
            self.assertEqual('', value['matrix']['include'][0]['key_secret'])

    def test_retained_branch_cannot_drift_package(self):
        with tempfile.TemporaryDirectory() as directory:
            self.source(directory, 'cn.plainledger')
            with self.assertRaises(ValueError):
                plan.make_plan('automatic', 'all', 'debug', 'owner/repo',
                               'refs/heads/ui/sky', 'a' * 40, directory)

    def test_pull_request_validates_base_branch_but_builds_merge_sha(self):
        with tempfile.TemporaryDirectory() as directory:
            self.source(directory, 'cn.plainledger.paper')
            value = plan.make_plan('automatic', 'all', 'debug', 'owner/repo',
                                   'refs/pull/7/merge', 'b' * 40, directory, 'ui/paper')
            self.assertEqual('b' * 40, value['matrix']['include'][0]['sha'])

    def test_automatic_cannot_request_historical_signing(self):
        with self.assertRaises(ValueError):
            plan.make_plan('automatic', 'all', 'release', 'owner/repo', 'refs/heads/main', 'a' * 40)

    def test_manual_pins_all_four_branches_before_matrix(self):
        calls = []
        def resolver(repo, branch, token):
            calls.append((repo, branch))
            return str(len(calls)) * 40
        value = plan.make_plan('manual', 'all', 'release', 'owner/repo',
                               'refs/heads/main', '', event_name='workflow_dispatch', resolver=resolver)
        self.assertEqual(4, len(value['matrix']['include']))
        self.assertEqual(['main', 'ui/paper', 'ui/sky', 'feature/shared-ledger'], [call[1] for call in calls])
        self.assertEqual('LEDGER_KEY_SKY_BASE64', value['matrix']['include'][2]['key_secret'])

    def test_manual_release_is_rejected_from_other_branch_or_event(self):
        for ref, event in [('refs/heads/ui/sky', 'workflow_dispatch'), ('refs/heads/main', 'push')]:
            with self.subTest(ref=ref, event=event), self.assertRaises(ValueError):
                plan.make_plan('manual', 'green', 'release', 'owner/repo', ref, '', event_name=event)

    def test_outputs_are_machine_readable_without_multiline_injection(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / 'outputs'
            plan.write_outputs(output, {'matrix': {'include': []}, 'variant': 'green'})
            values = dict(line.split('=', 1) for line in output.read_text().splitlines())
            self.assertEqual({'include': []}, json.loads(values['matrix']))
            with self.assertRaises(ValueError):
                plan.write_outputs(output, {'variant': 'green\nunsafe=value'})


if __name__ == '__main__':
    unittest.main()
