"""Select APK variants and pin source commits before any matrix job starts."""
import argparse
import json
import os
from pathlib import Path
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

CONFIG = Path(__file__).with_name('variants.json')
SHA = re.compile(r'[0-9a-fA-F]{40}')
REPOSITORY = re.compile(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+')


def load_variants():
    data = json.loads(CONFIG.read_text(encoding='utf-8'))
    variants = data['variants']
    if set(variants) != {'green', 'paper', 'sky', 'shared'}:
        raise ValueError('The four supported variants must be configured')
    return variants


def current_variant(source_root, variants, ref='', base_ref=''):
    manifest = ET.parse(Path(source_root) / 'android/AndroidManifest.xml').getroot()
    package = manifest.get('package')
    matches = [name for name, value in variants.items() if value['package_name'] == package]
    if len(matches) != 1:
        raise ValueError('The source manifest does not contain a supported application package')
    name = matches[0]
    branch = base_ref or (ref[len('refs/heads/'):] if ref.startswith('refs/heads/') else '')
    expected = next((key for key, item in variants.items() if item['branch'] == branch), None)
    if expected and name != expected:
        raise ValueError('A retained branch must keep its own application package')
    return name


def resolve_commit(repository, branch, token=''):
    if not REPOSITORY.fullmatch(repository):
        raise ValueError('Use an owner/repository name')
    url = ('https://api.github.com/repos/' + repository + '/git/ref/heads/'
           + urllib.parse.quote(branch, safe='/'))
    headers = {'Accept': 'application/vnd.github+json', 'User-Agent': 'PlainLedger-APK-CI',
               'X-GitHub-Api-Version': '2022-11-28'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    request = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            value = json.load(response)['object']
    except (urllib.error.URLError, KeyError, ValueError) as error:
        raise ValueError('Unable to resolve a supported source branch') from error
    if value.get('type') != 'commit' or not SHA.fullmatch(value.get('sha', '')):
        raise ValueError('A source branch must resolve to an exact commit')
    return value['sha'].lower()


def make_plan(mode, variant, build_type, repository, ref, sha, source_root='.',
              base_ref='', event_name='', resolver=resolve_commit, token=''):
    variants = load_variants()
    if mode == 'automatic':
        if build_type != 'debug':
            raise ValueError('Push and pull request builds use isolated debug signing only')
        if not SHA.fullmatch(sha):
            raise ValueError('Automatic builds require the exact event commit')
        name = current_variant(source_root, variants, ref, base_ref)
        if variant not in ('all', name):
            raise ValueError('The requested variant does not match the current source')
        names = [name]
        entries = [{'variant': name, 'ref': ref, 'sha': sha.lower(), 'key_secret': ''}]
    else:
        if variant not in ('all', *variants):
            raise ValueError('Choose a supported variant or all')
        if build_type == 'release' and (ref != 'refs/heads/main'
                                       or event_name not in ('', 'workflow_dispatch')):
            raise ValueError('Historical signing is available only for a manual run from main')
        names = list(variants) if variant == 'all' else [variant]
        entries = []
        for name in names:
            branch = variants[name]['branch']
            commit = resolver(repository, branch, token)
            entries.append({'variant': name, 'ref': 'refs/heads/' + branch, 'sha': commit,
                            'key_secret': 'LEDGER_KEY_' + name.upper() + '_BASE64'})
    selected = 'all' if len(names) == 4 else names[0]
    return {'matrix': {'include': entries}, 'variants': selected,
            'variant': names[0] if len(names) == 1 else 'all', 'build_type': build_type}


def write_outputs(path, plan):
    with Path(path).open('a', encoding='utf-8', newline='\n') as stream:
        for key, value in plan.items():
            encoded = json.dumps(value, separators=(',', ':')) if isinstance(value, dict) else value
            if '\n' in encoded or '\r' in encoded:
                raise ValueError('Workflow output must be a single line')
            stream.write(key + '=' + encoded + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mode', choices=('automatic', 'manual'), required=True)
    parser.add_argument('--variant', choices=('all', 'green', 'paper', 'sky', 'shared'), default='all')
    parser.add_argument('--build-type', choices=('debug', 'release'), default='debug')
    parser.add_argument('--source-root', type=Path, default=Path('.'))
    parser.add_argument('--repository', default=os.environ.get('GITHUB_REPOSITORY', ''))
    parser.add_argument('--ref', default=os.environ.get('GITHUB_REF', ''))
    parser.add_argument('--sha', default=os.environ.get('GITHUB_SHA', ''))
    parser.add_argument('--github-output', type=Path)
    args = parser.parse_args()
    plan = make_plan(args.mode, args.variant, args.build_type, args.repository, args.ref, args.sha,
                     args.source_root, os.environ.get('GITHUB_BASE_REF', ''),
                     os.environ.get('GITHUB_EVENT_NAME', ''), token=os.environ.get('GITHUB_TOKEN', ''))
    if args.github_output:
        write_outputs(args.github_output, plan)
    print(json.dumps(plan, indent=2))
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, ET.ParseError) as error:
        print('Build plan failed: ' + str(error), file=sys.stderr)
        sys.exit(1)
