#!/usr/bin/env python3
"""Which CI job groups a push needs (the `changes` job of .github/workflows/build.yml).

The files compared are those changed since the newest successful run of the workflow on
the branch, not just since the previous push: a run that failed or was cancelled leaves its
changes to be tested by the next one. Prints `name=true|false` lines for $GITHUB_OUTPUT;
`macos` (the macOS jobs) is true only for a run started by hand (workflow_dispatch).

    python3 tools/ci_areas.py                 # in CI (reads GITHUB_* variables, uses gh)
    python3 tools/ci_areas.py FILE [FILE..]   # what these changed files would run
"""
import os
import subprocess
import sys

AREAS = ('engine', 'bukkit', 'fabric', 'neoforge', 'forge')

# Changes that build or test nothing in CI (docs-only pushes do not start the workflow at
# all; tests/server and tests/singleplayer start real games and run only locally; Dependabot
# reads its settings itself).
NOTHING = ('docs/', 'LICENSE', 'THIRD-PARTY-NOTICES.txt', '.gitignore', 'tests/server/', 'tests/singleplayer/', '.github/dependabot.yml', '.github/ISSUE_TEMPLATE/')
ENGINE = ('core/', 'tests/', 'tools/', 'requirements', 'pytest.ini')
# Sources every mod build compiles.
SHARED = ('core/', 'mod-common/', 'mojang-compat/', 'test-mods/')
LOADERS = {'bukkit': ('bukkit-plugin/',), 'fabric': ('fabric-mod/',),
           'neoforge': ('neoforge-mod/',), 'forge': ('forge-',)}
# The workflow (whose matrices the harness tests read) and this script: everything.
EVERYTHING = ('.github/', 'tools/ci_areas.py')


def areas(paths):
    """The job groups a set of changed files needs. A path no rule knows runs everything."""
    need = dict.fromkeys(AREAS, False)
    for path in paths:
        if path.endswith('.md') or path.startswith(NOTHING):
            continue
        if path.startswith(EVERYTHING):
            return dict.fromkeys(AREAS, True)
        known = False
        if path.startswith(ENGINE):
            need['engine'] = known = True
        if path.startswith(SHARED):
            for loader in LOADERS:
                need[loader] = True
            known = True
        for loader, prefixes in LOADERS.items():
            if path.startswith(prefixes):
                need[loader] = known = True
        if not known:
            return dict.fromkeys(AREAS, True)
    return need


def _git(*args):
    return subprocess.run(['git', *args], capture_output=True, text=True)


def _last_success(workflow, branch):
    """Head commit of the newest successful run of this workflow on the branch, or None."""
    proc = subprocess.run(['gh', 'api', f'repos/{os.environ["GITHUB_REPOSITORY"]}/actions/workflows/{workflow}'
                           f'/runs?branch={branch}&status=success&per_page=1',
                           '-q', '.workflow_runs[0].head_sha // empty'], capture_output=True, text=True)
    if proc.returncode != 0:
        return None
    return proc.stdout.strip() or None


def changed_files():
    """Files changed since the base this run is measured from, or None for everything."""
    event = os.environ.get('GITHUB_EVENT_NAME')
    if event == 'workflow_dispatch':
        return None
    if event == 'pull_request':
        base = os.environ.get('PR_BASE')
    else:
        workflow = os.environ['GITHUB_WORKFLOW_REF'].split('@', 1)[0].rsplit('/', 1)[-1]
        base = _last_success(workflow, os.environ['GITHUB_REF_NAME'])
    head = os.environ.get('GITHUB_SHA', 'HEAD')
    # No base, or a base this history no longer contains (a force push): everything.
    if not base or _git('merge-base', '--is-ancestor', base, head).returncode != 0:
        return None
    diff = _git('-c', 'core.quotepath=off', 'diff', '--name-only', base, head)
    return diff.stdout.splitlines() if diff.returncode == 0 else None


def main():
    if len(sys.argv) > 1:
        need = areas(sys.argv[1:])
    else:
        files = changed_files()
        need = dict.fromkeys(AREAS, True) if files is None else areas(files)
        print(f'{len(files) if files is not None else "all"} changed files', file=sys.stderr)
    need['macos'] = os.environ.get('GITHUB_EVENT_NAME') == 'workflow_dispatch'
    for name, value in need.items():
        print(f'{name}={str(value).lower()}')


if __name__ == '__main__':
    main()
