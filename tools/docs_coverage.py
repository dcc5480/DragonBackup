"""Lists what the code offers and which docs mention each item: engine commands and
options, mod commands, settings, dragonbackup.* properties, DRAGONBACKUP_* environment
variables, tools, test files, autopilot ops and Java classes.

    python3 tools/docs_coverage.py             every item and the docs that name it
    python3 tools/docs_coverage.py --missing   only items no doc names
    python3 tools/docs_coverage.py --tests     test names per file: the edge cases the
                                               developer docs should account for

The match is by whole word, so it shows that an item has a home, not that the doc is
right. tests/ci/test_docs_coverage.py fails when an item has no home.
"""
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
# Gitignored notes in docs/ that only some machines have: never counted as a home.
LOCAL_DOCS = {'release-checklist.md', 'concerns.md', 'test-results.md'}
PKG = 'io/github/dcc5480/dragonbackup'


def docs():
    paths = [REPO / 'README.md', *sorted((REPO / 'docs').glob('*.md'))]
    return {p.name if p.parent.name == 'docs' else p.relative_to(REPO).as_posix(): p.read_text(encoding='utf-8')
            for p in paths if p.name not in LOCAL_DOCS}


def _files(*globs):
    return [p for g in globs for p in sorted(REPO.glob(g))]


def _found(pattern, files):
    text = '\n'.join(p.read_text(encoding='utf-8', errors='replace') for p in files)
    return sorted({m.group(1) for m in re.finditer(pattern, text)})


def inventory():
    main_java = ('core/src/main/java/**/*.java', 'mod-common/src/main/java/**/*.java')
    return {
        'cli command': _found(r'case "([a-z][a-z-]+)":', [REPO / f'core/src/main/java/{PKG}/core/cli/Main.java']),
        'cli option': _found(r'"(--[a-z][a-z0-9-]+)"', _files(f'core/src/main/java/{PKG}/core/cli/*.java')),
        'mod command': _found(r'case "([a-z_]+)":', [REPO / f'mod-common/src/main/java/{PKG}/DragonBackupCommands.java']),
        'setting': _found(r'(?m)^    public (?:boolean|int|long|float|String) ([a-z][A-Za-z]*) ?=',
                          [REPO / f'mod-common/src/main/java/{PKG}/DragonBackupConfig.java']),
        'property': _found(r'"(dragonbackup\.[A-Za-z.]+)"', _files(*main_java)),
        'env var': _found(r'\b(DRAGONBACKUP_[A-Z_]+)\b', _files(*main_java, 'tools/**/*.py', 'tests/**/*.py')),
        'tool': [p.relative_to(REPO).as_posix() for p in _files('tools/*.py', 'tools/*.sh', 'tools/harness/*.py', 'tools/tester/*')
                 if p.name != '__init__.py'],
        'test file': [p.relative_to(REPO).as_posix() for p in _files('tests/*/test_*.py')],
        'autopilot op': _found(r'(?:case |equals\()"([a-z_]+)"', _files('test-mods/*/src/**/Autopilot.java')),
        'java class': sorted({p.stem for p in _files(*main_java, '*-mod/src/main/java/**/*.java',
                                                     'forge-*/src/main/java/**/*.java', 'bukkit*/src/main/java/**/*.java')
                              if p.stem != 'package-info'}),
    }


def homes(kind, item, texts):
    key = item.split('/')[-1] if kind in ('tool', 'test file') else item
    pattern = re.compile(r'(?<![\w-])' + re.escape(key) + r'(?![\w-])')
    return [name for name, text in texts.items() if pattern.search(text)]


def missing():
    texts = docs()
    return [(kind, item) for kind, items in inventory().items() for item in items if not homes(kind, item, texts)]


def main(argv):
    if '--tests' in argv:
        for f in _files('tests/*/test_*.py'):
            names = re.findall(r'(?m)^(?:    )?def (test_\w+)', f.read_text(encoding='utf-8'))
            print(f'## {f.relative_to(REPO).as_posix()} ({len(names)})')
            for n in names:
                print('  ' + n[5:].replace('_', ' '))
        return 0
    texts = docs()
    gaps = 0
    for kind, items in inventory().items():
        print(f'## {kind} ({len(items)})')
        for item in items:
            where = homes(kind, item, texts)
            gaps += not where
            if where and '--missing' in argv:
                continue
            print(f'  {item}: {", ".join(where) if where else "-- no doc"}')
    return 1 if gaps and '--missing' in argv else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
