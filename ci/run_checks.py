"""Run the project's existing portable tests before producing an APK."""
import argparse
from pathlib import Path
import shutil
import subprocess
import sys


def run(command, root):
    print('Running ' + Path(command[0]).name + ' ' + str(command[1]), flush=True)
    subprocess.run([str(value) for value in command], cwd=root, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-root', type=Path, default=Path('.'))
    args = parser.parse_args()
    root = args.source_root.resolve()
    if not (root / 'android/AndroidManifest.xml').is_file():
        raise ValueError('The source root is not an Android ledger checkout')
    for tool in ('node', 'javac', 'java'):
        if shutil.which(tool) is None:
            raise ValueError('Required test runtime is unavailable: ' + tool)
    scripts = sorted(root.glob('test-*.cjs'))
    python_tests = sorted(root.glob('test-*.py'))
    if not scripts or not python_tests:
        raise ValueError('The source checkout must include the business test suites')
    for script in scripts:
        run(['node', script], root)
    for script in python_tests:
        run([sys.executable, script], root)
    output = root / 'build/ci-java'
    output.mkdir(parents=True, exist_ok=True)
    source = [root / name for name in (
        'android/src/cn/plainledger/PaymentParser.java',
        'android/src/cn/plainledger/PaymentScanSession.java',
        'android/src/cn/plainledger/PaymentWindowOwnership.java',
        'test/PaymentParserTest.java', 'test/PaymentScanSessionTest.java')]
    run(['javac', '-encoding', 'UTF-8', '--release', '8', '-d', output, *source], root)
    for main_class in ('PaymentParserTest', 'cn.plainledger.PaymentScanSessionTest'):
        run(['java', '-cp', output, main_class], root)
    print('Business, storage, theme and payment recognition tests passed.')
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print('Project checks failed: ' + str(error), file=sys.stderr)
        sys.exit(1)
