"""Writes docs/store-layout.md, for developers: the store database's tables (a Mermaid diagram),
the store format history, what each kind of store keeps (world, environment, private part,
mirror), the snapshot files' keys and the backup folder's layout.

    python3 tools/store_layout.py           write docs/store-layout.md
    python3 tools/store_layout.py --check   exit 1 if it is out of date

The tables, keys and folders come from stores this tool makes with the command-line tool
(core/build/libs/dragonbackup-cli.jar; build it first), backing up a small split world and
its game folder the way the mods do, with a mirror. The descriptions are below: a table,
column, store_meta key or path the stores have and this file does not describe (or the
reverse) stops it, so the page cannot quietly go stale. tests/ci/test_store_layout.py fails
when the page differs from what this tool writes.
"""
import gzip
import io
import json
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / 'tools'))
from java_cli import java_command, java_env  # noqa: E402
from make_store_fixture import write_world  # noqa: E402

OUT = REPO / 'docs' / 'store-layout.md'
STORE_JAVA = REPO / 'core/src/main/java/io/github/dcc5480/dragonbackup/core/store/BackupStore.java'
ENGINE_SOURCES = REPO / 'core/src/main/java'

# The store format each table, column and index came with (format 1: the rest of its table).
# Formats before 9 matter only for history: stores created before BackupStore.OLDEST_FORMAT
# are refused.
SINCE = {
    'chunks.content_hash': 2, 'files.content_hash': 2, 'region_timestamps': 2, 'store_meta': 2,
    'chunks.blob_hash': 3, 'chunk_volatile': 5, 'file_parts': 6, 'files.parts': 6,
    'files.encoding': 8, 'files.size': 8, 'file_parts.encoding': 8, 'index files_by_content': 8,
    'chunks.compression': 9, 'jar_groups': 13,
}
FORMAT_1 = {'regions', 'chunks', 'files'}

TABLES = {
    'regions': 'Each region file path, by number.',
    'chunks': 'Chunk versions, full or diffs.',
    'files': 'Versions of every other file, full or diffs.',
    'file_parts': 'Parts of files of 64 MiB or more (LargeFiles), each stored once.',
    'jar_groups': "Jar entries (JarGroups), each stored once, in groups of about 4 MiB; a jar's row in files holds its recipe.",
    'region_timestamps': "Each region file's timestamp table, per version.",
    'chunk_volatile': 'The save time and inhabited time of chunks saved again without other changes (VolatileFields), per region and version.',
    'store_meta': 'Format, identity and state (keys below).',
}
COLUMNS = {
    'regions.region_id': 'number of the region file',
    'regions.path': 'its path in the snapshot, such as world/region/r.0.0.mca',
    'chunks.region_id': 'the region file',
    'chunks.cx': "the chunk's place in its region file, 0-31",
    'chunks.cz': "the chunk's place in its region file, 0-31",
    'chunks.version': 'the snapshot that stored it',
    'chunks.is_diff': '1 for a diff against an earlier version',
    'chunks.data': 'the compressed chunk, or the diff',
    'chunks.content_hash': "a diff's: of its rebuilt NBT",
    'chunks.blob_hash': "a full version's: of its compressed bytes",
    'chunks.compression': "a diff's: how a restore compresses the rebuilt chunk",
    'files.path': 'its path in the snapshot',
    'files.version': 'the snapshot that stored it',
    'files.is_diff': '1 for a diff (NBT, append or byte diff) against an earlier version',
    'files.data': 'the content as encoding says, the diff, or the keys of its parts',
    'files.content_hash': "of the file's bytes (a large file's: of its parts' keys)",
    'files.parts': 'how many parts in file_parts; 0: none',
    'files.encoding': 'FileEncoding: 0 raw, 1 deflated, 2 same as another version, 3 jar recipe',
    'files.size': "the file's length, where known",
    'file_parts.key': "the part's hashes (16 bytes)",
    'file_parts.data': 'the part',
    'file_parts.encoding': 'raw or deflated',
    'jar_groups.id': 'group number',
    'jar_groups.meta': "each entry's form, lengths, hashes and diff base",
    'jar_groups.hash': "a check of the group's contents",
    'jar_groups.data': 'the entries, deflated together',
    'region_timestamps.region_id': 'the region file',
    'region_timestamps.version': 'the snapshot that stored it',
    'region_timestamps.data': "the region file's timestamp table",
    'chunk_volatile.region_id': 'the region file',
    'chunk_volatile.version': 'the snapshot that stored it',
    'chunk_volatile.data': 'the two values of each chunk saved again',
    'store_meta.key': 'name',
    'store_meta.value': 'text or JSON',
}
# Region rows are what these tables hang from (the diagram's lines).
RELATIONS = [
    ('regions', '||--o{', 'chunks', 'region_id'),
    ('regions', '||--o{', 'region_timestamps', 'region_id'),
    ('regions', '||--o{', 'chunk_volatile', 'region_id'),
    ('files', '}o--o{', 'file_parts', 'keys in data'),
    ('files', '}o--o{', 'jar_groups', 'recipe in data'),
]
META = {
    'format_version': 'The format the store was last written in (BackupStore.STORE_FORMAT_VERSION).',
    'created_format_version': 'The format it was created in; below BackupStore.OLDEST_FORMAT it is refused.',
    'store_id': "The store's identity; its private part and its mirrors have the same.",
    'next_version': 'The next snapshot number, kept when the newest snapshot is deleted so numbers are not used again.',
    'writing_snapshot': 'The snapshot a backup is writing (CutOffBackups): the next backup settles one never finished. Nothing clears it.',
    'change_mark': 'Set anew before rows are deleted or changed in place: a mirror synced at an older mark compares every row (MirrorSync).',
    'recovered_mark': 'The change mark the last recover set, while it is the current one.',
    'mirror_of': "A mirror's: the store_id of the store it mirrors.",
    'mirror_state': "A mirror's: what its last whole sync reached (change mark, format, highest rowid of each table).",
    'mirror_verified': "A mirror's: when it was last checked whole, and what the check found.",
}
# Paths in the backup folder and the mirror, with names made general (see general()).
PATHS = {
    'dragon_backups/': 'the backup folder (setting backupStore)',
    'dragon_backups/orphaned-data.json': 'what the next backups delete (temporary copies, what restores replaced)',
    'dragon_backups/<world>/': "the world's store",
    'dragon_backups/<world>/store.db': 'the database above',
    'dragon_backups/<world>/write.lock': 'held by the command writing the store',
    'dragon_backups/<world>/snapshots/': '',
    'dragon_backups/<world>/snapshots/<time>_<number>.json': "a snapshot's summary",
    'dragon_backups/<world>/snapshots/payloads/': '',
    'dragon_backups/<world>/snapshots/payloads/<time>_<number>.payload.json.gz': "a snapshot's list of chunks and files",
    'dragon_backups/<world>/private/': 'what stays on this computer',
    'dragon_backups/<world>/private/copy-index.json': 'what the last backup read, so the next skips unchanged files',
    'dragon_backups/<world>/private/logs/': '',
    'dragon_backups/<world>/private/logs/dragonbackup-<year>-<month>.log': "each command run for this store, a backup's environment part too",
    'dragon_backups/<world>/private/snapshots/': '',
    'dragon_backups/<world>/private/snapshots/<time>_<number>.json': "full paths, rules, who asked",
    'dragon_backups/<world>/private/store/': 'the private part: a store of its own',
    'dragon_backups/<world>/private/store/store.db': '',
    'dragon_backups/<world>/private/store/write.lock': '',
    'dragon_backups/<world>/private/store/snapshots/': 'under the same numbers',
    'dragon_backups/<world>/private/store/snapshots/<time>_<number>.json': '',
    'dragon_backups/<world>/private/store/snapshots/payloads/': '',
    'dragon_backups/<world>/private/store/snapshots/payloads/<time>_<number>.payload.json.gz': '',
    'dragon_backups/_environments/': '',
    'dragon_backups/_environments/<game folder>/': 'the environment store: the same (logs/ once a command runs for it alone)',
    '<mirror>/': 'a mirror (setting mirrors)',
    '<mirror>/<world>/': "each the same, without logs/ and copy-index.json",
    '<mirror>/_environments/': '',
    '<mirror>/_environments/<game folder>/': '',
}
GENERAL = [
    (r'\d{4}-\d{2}-\d{2}T\d{2}-\d{2}-\d{2}Z_\d+', '<time>_<number>'),
    (r'dragonbackup-\d{4}-\d{2}\.log', 'dragonbackup-<year>-<month>.log'),
]
KINDS = ('world', 'environment', 'private part', 'mirror')
SAMPLE_NOTE = 'in the sample stores'


def jar(step):
    out = io.BytesIO()
    with zipfile.ZipFile(out, 'w') as z:
        for i in range(3):
            z.writestr(zipfile.ZipInfo(f'example/C{i}.class', (2026, 1, 2, 3, 4, 6)), b'class %d ' % i * (200 + step))
    return out.getvalue()


def run(*args):
    proc = subprocess.run([*java_command(), '-q', *map(str, args)], capture_output=True, text=True, env=java_env())
    if proc.returncode != 0:
        raise SystemExit(f'store_layout: {args[0]} failed ({proc.returncode}):\n{proc.stdout}{proc.stderr}')


def make_stores(work: Path) -> dict:
    """A server game folder with a split world (world, world_nether), a mod jar, a config and
    a log, backed up three times as the mods do (mod-backup from a copy, with the
    environment, then mod-mirror), with a note, a deleted snapshot and a mirror check between."""
    game, mirror = work / 'server', work / 'mirror'
    backups = game / 'dragon_backups'
    world, nether = game / 'world', game / 'world_nether'
    for step in range(3):
        write_world(world, step)
        write_world(nether, step + 1)
        for rel, data in {'mods/example.jar': jar(step), 'config/example.cfg': f'step={step}\n'.encode(),
                          'logs/latest.log': b'line\n' * (100 * (step + 1))}.items():
            (game / rel).parent.mkdir(parents=True, exist_ok=True)
            (game / rel).write_bytes(data)
        # The copy the mods back up from; theirs is in .temp-copies (see files.md), this one
        # outside the backup folder, which shows only what the engine writes.
        copy = work / 'copy' / 'worlds'
        shutil.rmtree(copy.parent, ignore_errors=True)
        shutil.copytree(world, copy / 'world')
        shutil.copytree(nether, copy / 'world_nether')
        run('mod-backup', '--world-path', world, '--additional-world-path', nether, '--store-path', backups / 'world',
            '--restore-path', copy, '--world-name', 'world', '--environment-path', game, '--environment-name', 'server',
            '--exclude-path', world, '--exclude-path', nether, '--exclude-path', backups,
            '--mod-loader', 'fabric', '--mod-version', '1.0.0', '--mod-minecraft-version', '1.21.11')
        mirror_args = ['mod-mirror', '--store-path', backups / 'world', '--environment-store-path',
                       backups / '_environments' / 'server', '--mirror', mirror]
        if step == 1:
            run('--store', backups / 'world', 'note', '1', 'A note')
            run('--store', backups / 'world', 'delete', '1', '--confirm')
        if step == 2:
            mirror_args += ['--verify-every-hours', '0.0001']
        run(*mirror_args)
    shutil.rmtree(work / 'copy')
    return {'world': backups / 'world', 'environment': backups / '_environments' / 'server',
            'private part': backups / 'world' / 'private' / 'store', 'mirror': mirror / 'world',
            'backups': backups, 'mirror folder': mirror}


def connect(store: Path):
    return sqlite3.connect(f'file:{(store / "store.db").as_posix()}?immutable=1', uri=True)


def schema(store: Path):
    """[(table, [(column, type, pk)], [index])] from the store's database."""
    conn = connect(store)
    try:
        out = []
        names = [r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY rowid")]
        for name in names:
            cols = [(r[1], r[2] or 'ANY', r[5] > 0) for r in conn.execute(f'PRAGMA table_info("{name}")')]
            indexes = [r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = ? AND sql IS NOT NULL", (name,))]
            out.append((name, cols, indexes))
        return out
    finally:
        conn.close()


def meta_keys(store: Path):
    conn = connect(store)
    try:
        return {r[0] for r in conn.execute('SELECT key FROM store_meta')}
    finally:
        conn.close()


def format_history():
    """[(format, text)] from the "Store format history" comment in BackupStore.java."""
    text = STORE_JAVA.read_text(encoding='utf-8')
    m = re.search(r'Store format history: (.*?)\*/', text, re.S)
    body = ' '.join(line.strip().lstrip('*').strip() for line in m.group(1).splitlines())
    body = re.sub(r'\{@(?:link|code) ([^}]*)\}', r'\1', body).strip()
    parts = re.split(r';\s+(?=\d+ )', body)
    history = []
    for part in parts:
        n, rest = part.split(' ', 1)
        history.append((int(n), rest.rstrip('.').strip()))
    version = int(re.search(r'STORE_FORMAT_VERSION = (\d+);', text).group(1))
    numbers = [n for n, _ in history]
    if numbers != list(range(1, version + 1)):
        raise SystemExit(f'store_layout: the format history in BackupStore.java lists {numbers}, '
                         f'not 1 to STORE_FORMAT_VERSION ({version})')
    return history


def check_schema(tables):
    present = set()
    for name, cols, indexes in tables:
        present.add(name)
        present.update(f'{name}.{c}' for c, _, _ in cols)
        present.update(f'index {i}' for i in indexes)
    problems = []
    for item in sorted(present):
        table = item.split('.')[0]
        dated = item in SINCE or item in FORMAT_1 or (table in SINCE or table in FORMAT_1) and '.' in item
        if not dated:
            problems.append(f'{item}: give the format it came with in SINCE')
        if not item.startswith('index ') and item not in TABLES and item not in COLUMNS:
            problems.append(f'{item}: describe it in TABLES or COLUMNS')
    for item in [*SINCE, *TABLES, *COLUMNS]:
        if item not in present:
            problems.append(f'{item}: described here but not in the store')
    return problems


def since(item):
    if item in SINCE:
        return SINCE[item]
    return SINCE.get(item.split('.')[0], 1)


def general(path: str) -> str:
    for pattern, repl in GENERAL:
        path = re.sub(pattern, repl, path)
    return path


def tree_paths(root: Path, prefix: str, names: dict) -> list:
    out = set()
    for p in root.rglob('*'):
        rel = p.relative_to(root).as_posix()
        for real, shown in names.items():
            rel = re.sub(rf'(^|/){re.escape(real)}(?=/|$)', rf'\g<1>{shown}', rel)
        out.add(prefix + general(rel) + ('/' if p.is_dir() else ''))
    return sorted(out | {prefix})


def render_tree(paths: list) -> list:
    """Paths (folders ending in /) as an indented tree, each with its description."""
    lines = []
    width = 52
    for path in paths:
        parts = path.rstrip('/').split('/')
        depth = len(parts) - 1
        name = parts[-1] + ('/' if path.endswith('/') else '')
        label = ('    ' * depth) + name
        note = PATHS[path]
        lines.append(f'{label:<{width}} {note}'.rstrip() if note else label)
    return lines


def json_keys(obj, prefix='', depth=2):
    out = []
    if isinstance(obj, dict):
        for k, v in obj.items():
            out.append(prefix + k)
            if depth > 1 and isinstance(v, dict):
                out += json_keys(v, prefix + k + '.', depth - 1)
    return out


def newest(folder: Path, pattern: str):
    files = sorted(folder.glob(pattern))
    return files[-1] if files else None


def snapshot_keys(stores):
    """{file kind: {key: set of store kinds}} from each store's newest snapshot files."""
    out = {'summary': {}, 'payload': {}, 'private': {}}
    for kind in KINDS:
        store = stores[kind]
        summary = json.loads(newest(store / 'snapshots', '*.json').read_text(encoding='utf-8'))
        for key in json_keys(summary):
            if key.startswith('stats.'):
                key = 'stats.*'
            out['summary'].setdefault(key, set()).add(kind)
        payload = json.loads(gzip.decompress(newest(store / 'snapshots' / 'payloads', '*.gz').read_bytes()))
        for section, entries in payload.items():
            out['payload'].setdefault(section, set()).add(kind)
            if not isinstance(entries, dict):
                continue
            for entry in entries.values():
                # A file entry without modes or times is its reference alone.
                for key in entry if isinstance(entry, dict) else ['']:
                    key = re.sub(r'^-?\d+,-?\d+$', '<x>,<z>', key)
                    out['payload'].setdefault(f'{section}.<path>' + (f'.{key}' if key else ''), set()).add(kind)
        private = newest(store / 'private' / 'snapshots', '*.json') if (store / 'private').is_dir() else None
        if private:
            for key in json_keys(json.loads(private.read_text(encoding='utf-8')), depth=1):
                out['private'].setdefault(key, set()).add(kind)
    return out


def marks(kinds):
    return ' | '.join('✓' if k in kinds else '' for k in KINDS)


def render(stores) -> str:
    tables = schema(stores['world'])
    problems = check_schema(tables)
    for kind in KINDS:
        if [(n, c) for n, c, _ in schema(stores[kind])] != [(n, c) for n, c, _ in tables]:
            problems.append(f'the {kind} store has other tables or columns than the world store')
    meta = {kind: meta_keys(stores[kind]) for kind in KINDS}
    seen_meta = set().union(*meta.values())
    sources = '\n'.join(p.read_text(encoding='utf-8') for p in ENGINE_SOURCES.rglob('*.java'))
    problems += [f'store_meta key {k}: describe it in META' for k in sorted(seen_meta - set(META))]
    problems += [f'store_meta key {k}: described in META but not in the engine' for k in META if f'"{k}"' not in sources
                 and f"'{k}'" not in sources]
    paths = (tree_paths(stores['backups'], 'dragon_backups/', {'world': '<world>', 'server': '<game folder>'})
             + tree_paths(stores['mirror folder'], '<mirror>/', {'world': '<world>', 'server': '<game folder>'}))
    # A mirror's and the environment store's files repeat the world store's: shown once.
    shown = [p for p in paths if not re.match(r'(dragon_backups/_environments/[^/]+|<mirror>/<world>|<mirror>/_environments/[^/]+)/.', p)]
    problems += [f'{p}: describe it in PATHS' for p in shown if p not in PATHS]
    problems += [f'{p}: described in PATHS but not in the sample folders' for p in PATHS if p not in paths]
    if problems:
        raise SystemExit('store_layout: tools/store_layout.py does not match the stores:\n  ' + '\n  '.join(problems))
    keys = snapshot_keys(stores)
    history = format_history()

    out = []
    w = out.append
    w('# Store layout')
    w('')
    w('<!-- Written by tools/store_layout.py: change that, not this page. -->')
    w('')
    w('For developers: what a store holds, in which format, and where. Made by')
    w('`tools/store_layout.py` from stores it backs up with the engine, the way the mods do (a')
    w('server with a world split into `world` and `world_nether`, its game folder, a mirror);')
    w('`tests/ci/test_store_layout.py` fails when this page no longer matches them (on macOS and')
    w('Linux: Windows records no file modes). The tables are described in')
    w('[the engine](java-engine.md#the-store), the folders players see in')
    w('[files and folders](files.md).')
    w('')
    w('## The database')
    w('')
    w('`store.db` in every store (SQLite). Every kind of store has the same tables; which hold')
    w('rows depends on what was backed up. A version is numbered by the snapshot that stored')
    w('it. "Format" is the store format a table or column came with; stores created before')
    w('format 9 are refused.')
    w('')
    w('```mermaid')
    w('erDiagram')
    for a, rel, b, label in RELATIONS:
        w(f'    {a} {rel} {b} : "{label}"')
    for name, cols, _ in tables:
        w(f'    {name} {{')
        for col, typ, pk in cols:
            n = since(f'{name}.{col}')
            w(f'        {typ} {col}{" PK" if pk else ""}{f" " + chr(34) + "format " + str(n) + chr(34) if n > 1 else ""}')
        w('    }')
    w('```')
    w('')
    w('| Table | Format | Holds |')
    w('|---|---|---|')
    for name, cols, indexes in tables:
        w(f'| `{name}` | {since(name)} | {TABLES[name]} |')
    w('')
    w('| Column | Type | Format | What it is |')
    w('|---|---|---|---|')
    for name, cols, _ in tables:
        for col, typ, pk in cols:
            w(f'| `{name}.{col}` | {typ}{" (key)" if pk else ""} | {since(f"{name}.{col}")} | {COLUMNS[f"{name}.{col}"]} |')
    index_list = [(name, i) for name, _, indexes in tables for i in indexes]
    if index_list:
        w('')
        for name, i in index_list:
            w(f'Index `{i}` on `{name}` (format {since("index " + i)}): full versions by content hash, to store each content once.')
    w('')
    w('## Format history')
    w('')
    w('From the comment on `BackupStore.STORE_FORMAT_VERSION`, with the tables and columns each')
    w('format added.')
    w('')
    w('| Format | Change | Added |')
    w('|---|---|---|')
    for n, text in history:
        added = sorted(k for k, v in SINCE.items() if v == n)
        if n == 1:
            added = sorted(FORMAT_1)
        w(f'| {n} | {text} | {", ".join(f"`{a}`" for a in added)} |')
    w('')
    w('## Kinds of store')
    w('')
    w('A **world** store (`dragon_backups/<world>`) and an **environment** store')
    w('(`dragon_backups/_environments/<game folder>`) each have a **private part**')
    w('(`private/store`, a store of its own under the same snapshot numbers) for files the rules')
    w('keep private. A **mirror** is a whole copy of a store and its private part, kept by the')
    w('sync. The world and environment stores of one backup name each other in their snapshots.')
    w('')
    w(f'### store_meta keys')
    w('')
    w(f'✓: {SAMPLE_NOTE}.')
    w('')
    w(f'| Key | {" | ".join(KINDS)} | What it is |')
    w(f'|---|{"---|" * len(KINDS)}---|')
    for key, text in META.items():
        w(f'| `{key}` | {marks({k for k in KINDS if key in meta[k]})} | {text} |')
    w('')
    w('### Snapshot summaries')
    w('')
    w(f'`snapshots/<time>_<number>.json`: the keys {SAMPLE_NOTE} (others appear when they')
    w('apply: Manifests.java). `stats.*` is about 90 counts, sizes and times.')
    w('')
    w(f'| Key | {" | ".join(KINDS)} |')
    w(f'|---|{"---|" * len(KINDS)}')
    for key, kinds in keys['summary'].items():
        w(f'| `{key}` | {marks(kinds)} |')
    w('')
    w('### Snapshot payloads')
    w('')
    w('`snapshots/payloads/<time>_<number>.payload.json.gz`: each region file (its chunks by')
    w('place, `_`-keys about the file) and each other file. A chunk or file names the version')
    w('that holds it; the payload may be a delta against an earlier one.')
    w('')
    w(f'| Key | {" | ".join(KINDS)} |')
    w(f'|---|{"---|" * len(KINDS)}')
    for key, kinds in keys['payload'].items():
        w(f'| `{key}` | {marks(kinds)} |')
    w('')
    w('### Private snapshot data')
    w('')
    w('`private/snapshots/<time>_<number>.json`: what stays on this computer. A private part has')
    w('none of its own.')
    w('')
    w(f'| Key | {" | ".join(KINDS)} |')
    w(f'|---|{"---|" * len(KINDS)}')
    for key, kinds in keys['private'].items():
        w(f'| `{key}` | {marks(kinds)} |')
    w('')
    w('## Folders')
    w('')
    w('The backup folder after backups by a mod, and a mirror folder. The environment store and')
    w("the mirrors have the world store's layout, with the differences noted. The mods' own")
    w('files, temporary copies and what restores leave beside the game folder are in')
    w('[files and folders](files.md).')
    w('')
    w('```text')
    out += render_tree(shown)
    w('```')
    w('')
    return '\n'.join(out)


def generate() -> str:
    with tempfile.TemporaryDirectory(prefix='store-layout-') as tmp:
        return render(make_stores(Path(tmp)))


def main():
    text = generate()
    if '--check' in sys.argv[1:]:
        current = OUT.read_text(encoding='utf-8') if OUT.exists() else ''
        if current != text:
            print('docs/store-layout.md is out of date: run python3 tools/store_layout.py')
            sys.exit(1)
        print('docs/store-layout.md is up to date')
        return
    OUT.write_text(text, encoding='utf-8', newline='\n')
    print(f'wrote {OUT.relative_to(REPO)}')


if __name__ == '__main__':
    main()
