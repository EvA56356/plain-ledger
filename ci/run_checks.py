"""Run the project's existing portable tests before producing an APK."""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile


def run(command, root):
    print('Running ' + Path(command[0]).name + ' ' + str(command[1]), flush=True)
    subprocess.run([str(value) for value in command], cwd=root, check=True)


def java_tests(root):
    sources = sorted((root / 'test').rglob('*.java'))
    main_classes = []
    for source in sources:
        content = source.read_text(encoding='utf-8')
        if re.search(r'public\s+static\s+void\s+main\s*\(', content):
            package = re.search(r'^\s*package\s+([\w.]+)\s*;', content, re.MULTILINE)
            main_classes.append((package.group(1) + '.' if package else '') + source.stem)
    if not sources or not main_classes:
        raise ValueError('The source checkout must include executable Java test suites')
    return sources, main_classes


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
    sources, main_classes = java_tests(root)
    sourcepath = os.pathsep.join(str(root / name) for name in ('android/src', 'test'))
    with tempfile.TemporaryDirectory(prefix='plain-ledger-java-') as directory:
        output = Path(directory)
        run(['javac', '-encoding', 'UTF-8', '--release', '8', '-sourcepath', sourcepath,
             '-d', output, *sources], root)
        for main_class in main_classes:
            run(['java', '-cp', output, main_class], root)
    print('Business, storage, theme and payment recognition tests passed.')
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print('Project checks failed: ' + str(error), file=sys.stderr)
        sys.exit(1)
