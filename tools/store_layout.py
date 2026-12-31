"""Writes docs/store-layout.md, for developers: the store database's tables (a Mermaid diagram),
the store format history, what each kind of store keeps (world, environment, private section,
mirror), the snapshot files' keys, the forms their values and the rows take, and the backup
folder's layout.

    python3 tools/store_layout.py           write docs/store-layout.md
    python3 tools/store_layout.py --check   exit 1 if it is out of date

Everything listed comes from stores this tool makes with the command-line tool
(core/build/libs/dragonbackup-cli.jar; build it first): an ordinary sample, a split world
and its game folder backed up the way the mods do, with a mirror; then the edge cases
(CASES), each a step on a second store whose new keys, forms, rows and files the page names
it for. The descriptions are below: a table, column, key, form, row or path the stores have
and this file does not describe (or the reverse) stops it, and so does a key the engine
names (a *_KEY constant) that no sample shows and NOT_SHOWN does not explain, so the page
cannot quietly go stale. tests/ci/test_store_layout.py fails when the page differs from what
this tool writes.
"""
import gzip
import io
import json
import os
import random
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import zipfile
import zlib
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / 'tools'))
from java_cli import java_command, java_env  # noqa: E402
from make_store_fixture import CORPUS, write_world  # noqa: E402
from storeinfo import unhold  # noqa: E402
from mcdata.chunks import decompress_chunk_blob, engine_reproducible_chunk  # noqa: E402
from mcdata.nbt import Long, parse_nbt, serialize_nbt  # noqa: E402
from mcdata.region import EXTERNAL_CHUNK_FLAG, RegionFileWriter  # noqa: E402

OUT = REPO / 'docs' / 'store-layout.md'
ENGINE_SOURCES = REPO / 'core/src/main/java'
ENGINE = ENGINE_SOURCES / 'io/github/dcc5480/dragonbackup/core'
STORE_JAVA = ENGINE / 'store/BackupStore.java'
MANIFESTS_JAVA = ENGINE / 'snapshot/Manifests.java'
# Where the engine names the keys of snapshots and store_meta (the constants checked below).
KEY_SOURCES = [MANIFESTS_JAVA, ENGINE / 'snapshot/SnapshotCreator.java', ENGINE / 'snapshot/CutOffBackups.java',
               ENGINE / 'store/MirrorSync.java', ENGINE / 'store/StoreSize.java', ENGINE / 'snapshot/StoreDamage.java']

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
    'store_id': "The store's identity; its private section and its mirrors have the same.",
    'next_version': 'The next snapshot number, kept when the newest snapshot is deleted so numbers are not used again.',
    'snapshots': 'The snapshots the store holds, as ranges ("0-5,7"): one without its summary was lost, not deleted, so its rows are kept (BackupStore.missingSnapshots).',
    'writing_snapshot': 'The snapshot a backup is writing (CutOffBackups): the next backup settles one never finished. Nothing clears it.',
    'read_all_next': "The next backup reads every file: set when a mod's check of a backup found a difference after one that did not, or the check of the store found damage.",
    'damaged_versions': 'The stored versions known to be damaged (StoreDamage): no backup uses them; the one that repairs them takes them off.',
    'change_mark': 'Set anew before rows are deleted or changed in place: a mirror synced at an older mark compares every row (MirrorSync).',
    'recovered_mark': 'The change mark the last recover set, while it is the current one: rows the store lacks are ones the recover lost, which its mirrors keep.',
    'mirror_of': "A mirror's: the store_id of the store it mirrors.",
    'mirror_state': "A mirror's: what its last whole sync reached (change mark, format, highest rowid of each table).",
    'mirror_verified': "A mirror's: when its rolling check last ended a pass through all of it, and what the pass found.",
    'mirror_check': "A mirror's: where its rolling check is (the region file or file each cursor last checked, the main section's and the private section's), the keys to check again after a sync repaired them, and the pass's start and problems so far.",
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
    'dragon_backups/<world>/private/copy-index.json': 'what the last backup read or restore left, to skip unchanged files',
    'dragon_backups/<world>/private/store-check.json': 'how far the rolling check of the store is (StoreCheck)',
    'dragon_backups/<world>/private/logs/': '',
    'dragon_backups/<world>/private/logs/dragonbackup-<year>-<month>.log': "each command run for this store (a world backup logs its environment store's run here too)",
    'dragon_backups/<world>/private/snapshots/': '',
    'dragon_backups/<world>/private/snapshots/<time>_<number>.json': "full paths, rules, who asked",
    'dragon_backups/<world>/private/store/': 'the private section: a store of its own',
    'dragon_backups/<world>/private/store/store.db': '',
    'dragon_backups/<world>/private/store/write.lock': '',
    'dragon_backups/<world>/private/store/snapshots/': 'under the same numbers',
    'dragon_backups/<world>/private/store/snapshots/<time>_<number>.json': '',
    'dragon_backups/<world>/private/store/snapshots/payloads/': '',
    'dragon_backups/<world>/private/store/snapshots/payloads/<time>_<number>.payload.json.gz': '',
    'dragon_backups/_environments/': '',
    'dragon_backups/_environments/<game folder>/': 'the environment store: the same (logs/ once a command runs for it alone)',
    '<mirror>/': 'a mirror (setting mirrors)',
    '<mirror>/<world>/': "each the same, but of logs/notify/ only failed runs' status files",
    '<mirror>/_environments/': '',
    '<mirror>/_environments/<game folder>/': '',
    # Only in the edge cases.
    'dragon_backups/<world>/snapshots/payloads/<time>_<number>.edited-<time>.payload.json.gz':
        'the payload of a snapshot an edit changed (remove, rewrite), written beside the one it replaces',
    'dragon_backups/<world>/private/store/snapshots/payloads/<time>_<number>.edited-<time>.payload.json.gz':
        "the private section's payload of a snapshot an edit changed",
    'dragon_backups/<world>/store.db.damaged-<time>': 'the database recover replaced, kept unchanged (with its -wal and -shm files)',
    'dragon_backups/<world>/store.db.damaged-<time>-shm': '',
    'dragon_backups/<world>/store.db.damaged-<time>-wal': '',
    'dragon_backups/<world>/private/store/store.db.damaged-<time>': "the private section's database recover replaced",
    'dragon_backups/<world>/private/store/store.db.damaged-<time>-shm': '',
    'dragon_backups/<world>/private/store/store.db.damaged-<time>-wal': '',
    'dragon_backups/<world>/private/logs/partial-snapshot-<number>.json': 'what a cut-off zip held, for its partial snapshot',
}
# Keys of maps whose keys are data (paths, folders, chunks), shown as a placeholder.
DATA_KEYS = {
    'private|symlinks': '<path>',
    'private|policy_rules': '<folder>',
    'summary|edits[].chunks': '<region>',
}
# What keys mean, where the engine's constant for them has no comment to take it from
# (those come from Manifests.java), or there is no constant. By the key, or by its last part.
NOTES = {
    # Summaries
    'summary|version': 'the snapshot number',
    'summary|name': 'its name (backup -n), or null',
    'summary|snapshot_kind': '"world" or "environment"',
    'summary|minecraft_version': 'the Minecraft version level.dat names, if any',
    'summary|data_version': "level.dat's DataVersion, if any",
    'summary|world_name': "the world's name",
    'summary|created_at': 'when it was taken (ISO 8601)',
    'summary|enable_diffs': 'false: changed chunks and files were stored whole (--disable-diffs)',
    'summary|keys_exact': 'true: a backslash in a path is part of a name, not a separator (format 7; BackupStore.normalizeKey)',
    'summary|metadata': 'what the backup was given and its links to other snapshots (below)',
    'summary|engine': '"java"',
    'summary|dragonbackup_version': 'the version of the jar that wrote it, when run from a built one (Manifests.putWriter)',
    'summary|store_format': 'the store format it was written in (the store may be upgraded since)',
    'summary|stats': 'what the backup did: counts, sizes and times, for reports; nothing reads them back',
    'summary|stats.*': '',
    'summary|payload_file': 'its payload, relative to snapshots/',
    'summary|payload_format': '"json.gz"',
    'summary|payload_delta_of': 'the full payload its payload is a delta of',
    'summary|regions_count': 'how many region files it lists',
    'summary|other_files_count': 'how many other files it lists',
    'summary|chunk_range': 'a chunk range backup\'s range (ChunkRange)',
    'summary|chunk_range.region_dir': 'the folder of the region files it covers',
    'summary|chunk_range.from': 'one corner, in chunks',
    'summary|chunk_range.to': 'the other corner',
    'summary|chunk_range.base_snapshot': 'the snapshot the rest of the world is listed as',
    'summary|edits[].at': 'when',
    'summary|edits[].action': '"removed" or "rewritten"',
    'summary|edits[].note': 'why (--note)',
    'summary|edits[].paths_removed': 'how many files and region files it lost, not their names',
    'summary|edits[].files': 'the files rewritten, which validating the snapshot against its world leaves out',
    'summary|edits[].chunks': 'the chunks rewritten, by region file',
    'summary|metadata.note': 'its note (backup --note, the note command)',
    'summary|metadata.linked_environment_snapshot_version': "a world snapshot's: the environment snapshot taken with it",
    'summary|metadata.linked_environment_name': "the environment's name",
    'summary|metadata.linked_environment_store': "a world snapshot's: the environment store, relative to the backup folder when inside it (in full in the private data)",
    'summary|metadata.linked_world_name': "an environment snapshot's: the world's name",
    'summary|metadata.linked_world_snapshot_version': "an environment snapshot's: the world snapshot taken with it",
    'summary|metadata.linked_world_store': "an environment snapshot's: the world store, as linked_environment_store",
    'summary|metadata.environment_store': "an environment snapshot's: its own store, as linked_environment_store",
    'summary|metadata.policy_patterns': 'the rules given on the command line (--exclude and the others)',
    'summary|metadata.world_root_names': "the world folders' names (a Bukkit server's several)",
    'summary|metadata.primary_world_root_name': "the main world folder's name",
    'summary|metadata.dragonbackup_mod_loader': 'the mod that ran the backup: its loader',
    'summary|metadata.dragonbackup_mod_version': 'its version',
    'summary|metadata.dragonbackup_mod_minecraft_version': 'the Minecraft version it was built for',
    'summary|metadata.dragonbackup_mod_runtime': 'its jar, by name',
    'summary|metadata.dragonbackup_engine': '"java"',
    'summary|metadata.source_size': 'the size of what was backed up, in bytes',
    'summary|metadata.private_snapshot': "the private section's snapshot holding its private files",
    'summary|metadata.partial.reason': '"cut-off backup" or "cut-off zip"',
    'summary|metadata.partial.name': "the cut-off backup's name",
    'summary|metadata.partial.chunks_written': 'chunks the cut-off backup had written',
    'summary|metadata.partial.files_written': 'files the cut-off backup had written',
    'summary|metadata.partial.listed_as_before_from': 'the snapshot what it lacks is listed as',
    'summary|metadata.partial.archive': 'the zip',
    'summary|metadata.partial.members_whole': 'how many files the zip held whole',
    'summary|metadata.partial.member_cut': 'the file the zip was cut in',
    'summary|metadata.partial.member_cut_bytes_read': 'how much of it the zip held',
    'summary|metadata.partial.member_cut_kept_as': 'where its start is kept (.dragonbackup-partial/)',
    'summary|metadata.partial.region_files_as_before': 'region files listed as in the snapshot before',
    'summary|metadata.partial.files_as_before': 'other files listed as in the snapshot before',
    'summary|metadata.partial.chunks_as_before': 'chunks listed as in the snapshot before',
    'summary|metadata.imported_at': 'when it was imported',
    'summary|metadata.source_saved_at': 'when the imported world was last saved',
    'summary|metadata.import_validated': 'true once the import checked it against its source',
    # Payloads
    'payload|regions': 'region files, by path',
    'payload|other_files': 'every other file, by path',
    'payload|delta_of': 'a delta\'s: the full payload it is applied to, relative to snapshots/',
    'payload|regions.<path>.<x>,<z>': "a chunk, by its place in the region file: its reference",
    'payload|regions.<path>._ts': 'the snapshot whose region_timestamps row holds its timestamp table',
    'payload|regions.<path>._file_size': "the region file's length",
    'payload|regions.<path>._empty': 'true: a region file with no chunks',
    'payload|other_files.<path>.ref': 'its reference',
    'payload|other_files.<path>.mode': 'its permission bits (none on Windows)',
    'payload|other_files.<path>._error': 'why it could not be read: listed, not stored, not restored',
    # Private data
    'private|world_root': "a world snapshot's: the world folder, in full",
    'private|environment_root': "an environment snapshot's: the game folder, in full",
    'private|linked_world_root': "an environment snapshot's: the world folder, in full",
    'private|linked_world_roots': "an environment snapshot's: each world folder, in full",
    'private|linked_environment_root': "a world snapshot's: the game folder, in full",
    'private|linked_environment_store': "a world snapshot's: the environment store, in full",
    'private|environment_store': "an environment snapshot's: its own store, in full",
    'private|linked_world_store': "an environment snapshot's: the world store, in full",
    'private|policy_files': 'the rules files read, in full',
    'private|policy_rules.<folder>': 'the rules for one folder ("": the whole folder), in order',
    'private|symlinks.<path>': "a link's target",
    'private|import_source': 'what the import read it from',
    'private|initiated_by': 'who asked for the backup (--initiated-by): kind, and a player\'s name and UUID',
    'private|initiated_by.kind': 'player, console, schedule, ...',
    'private|initiated_by.name': '',
    'private|initiated_by.uuid': '',
}
# Value forms in payloads (form()) and what they mean.
FORMS = {
    'chunk|N': 'stored whole in snapshot N',
    'chunk|D:N:N': 'a diff stored in snapshot N against the version of snapshot B (D:N:B)',
    'chunk|R:N': 'not in the region file any more; was stored whole in N',
    'file|N': 'stored whole in snapshot N',
    'file|D:N:N': 'a diff stored in snapshot N against the version of snapshot B (D:N:B)',
    'file|R:N': 'removed since the previous snapshot; was stored whole in N',
    'file|RD:N:N': 'removed since the previous snapshot; was a diff (as D:N:B)',
    'file entry|{"ref": …}': 'its reference with its mode, modification time and the other keys below',
    'file entry|{"_error": …}': 'listed but not read: why (not restored)',
    'file entry|null': 'in a delta payload: gone since the full payload',
    'region entry|null': 'in a delta payload: gone since the full payload',
    'region key|null': "in a delta payload: a key of the region file's the full payload has and it has not",
    'file path|.dragonbackup-partial/<path>': 'in a partial snapshot of a cut-off zip: the start of the file the zip was cut in',
    'summary|payload of an earlier snapshot': "payload_file names an earlier snapshot's payload: nothing changed",
}
# Row forms (rows()) and what they mean.
ROWS = {
    'chunks|whole': 'a chunk as the region file holds it (compressed)',
    'chunks|diff': 'a diff against an earlier version, with the compression to rebuild it in',
    'files|whole, encoding 0': "the file's bytes",
    'files|whole, encoding 1': 'deflated (raw deflate, level 6)',
    'files|whole, encoding 2': 'the same as another stored version of 4 KiB or more: its version and path',
    'files|whole, encoding 3': "a jar's recipe; its entries are in jar_groups",
    'files|whole, encoding 0, in parts': "a file of 64 MiB or more: its parts' keys, the parts in file_parts",
    'files|diff, NBT': 'a diff of an NBT file',
    'files|diff, append': 'tag 0x03: the bytes added to the end of the base version',
    'files|diff, append to another file': 'tag 0x04: the bytes added to another file (a log renamed on a restart)',
    'file_parts|encoding 0': 'a part as it is',
    'file_parts|encoding 1': 'a part, deflated',
    'jar_groups|stored': 'an entry the jar holds uncompressed',
    'jar_groups|level': 'its content; a restore compresses it at the level the jar had',
    'jar_groups|pending': 'kept as the jar has it, until recompress-jars stores its content or makes it verbatim',
    'jar_groups|verbatim': 'kept as the jar has it: no level of standard zlib writes those bytes',
    'jar_groups|erased': 'no jar names it any more: overwritten with zeros',
    'jar_groups|diff': 'a byte diff of an older version of the entry (ByteDiff)',
    'region_timestamps|row': '',
    'chunk_volatile|row': '',
    'regions|row': '',
}
# Forms the format allows that no sample shows, and why.
FORMS_NOT_SHOWN = {
    'chunk|null': ('in a delta payload: gone since the full payload (Manifests.applyDelta)',
                   'a backup marks a chunk gone from its region file R:N instead'),
    'file entry|a reference alone': ('a file with neither mode nor time',
                                     'Windows records no modes, and only stores before format 12 no times'),
}
# Keys the engine names that no sample shows, and why.
NOT_SHOWN = {
    '_file_hash': 'written by the first engines for a region file, before _file_xxh3; read and dropped, never written',
    'attrs': 'only on macOS (a Finder alias keeps its Finder info), so the samples, alike on every system, have none',
    'read_all_next': "set only when a mod's check of a backup finds a difference, or the check of the store finds damage; the next backup clears it",
    'damaged_versions': 'only while a store is damaged (StoreDamage)',
}
# The edge cases, in the order they run, each a step on the second sample store (a world in a
# game folder, backed up with the command-line tool).
CASES = {
    'backup': 'a world (with 300 small files and a region file with no chunks) and its game folder (two jars, one compressed by another library), backed up with the command-line tool',
    'named, with a note': 'backup -n and --note',
    'chunk in a .mcc file': 'a chunk too large for its region file, in a c.<x>.<z>.mcc file',
    'file of 64 MiB': 'a file backed up in parts, most of them zeros',
    'two files alike': 'two files of 8 KiB with the same bytes',
    'link and empty folder': 'a symbolic link and a folder with nothing in it',
    'file not readable': 'a file changed that the backup can no longer read',
    'logs grown and renamed': 'a log that grew, and a log of 1 MiB renamed with lines added',
    'chunk saved again': 'a chunk Minecraft saved again with only its save and inhabited times changed',
    'region file moved': "a dimension's region file moved to 26.1's dimensions/ layout",
    'file changed, time kept': 'a file changed without a new modification time, read by backup --read-all',
    'NBT file changed': "level.dat saved again with its time one tick later",
    'files deleted': 'a file, a log stored as a diff, the region file with no chunks and the file not readable deleted',
    'chunk range': 'backup --from --to: one chunk',
    'cut-off backup kept': 'a backup cut off before its snapshot was written, kept by the next with --keep-cut-off',
    'paths removed': 'remove --path of a file from every snapshot',
    'text rewritten': 'rewrite of a text in every version',
    'jar entries recompressed': 'recompress-jars on the environment store',
    'jar removed': 'remove of a jar from every environment snapshot',
    'recover': 'recover --force',
    'mirror': 'mod-mirror of both stores',
    'import of a cut-off zip': 'import of a zip of the world and of a copy of it cut off',
}
GENERAL = [
    (r'\d{4}-\d{2}-\d{2}T\d{2}-\d{2}-\d{2}Z_\d+', '<time>_<number>'),
    (r'dragonbackup-\d{4}-\d{2}\.log', 'dragonbackup-<year>-<month>.log'),
    (r'edited-\d{8}T\d{6}Z', 'edited-<time>'),
    (r'damaged-\d{8}-\d{6}', 'damaged-<time>'),
    (r'partial-snapshot-\d+\.json', 'partial-snapshot-<number>.json'),
]
KINDS = ('world', 'environment', 'private section', 'mirror')
XZ = re.compile(r'^-?\d+,-?\d+$')
JAR_FORMS = {0: 'stored', 253: 'pending', 254: 'erased', 255: 'verbatim'}


def jar(step, level=None):
    """A mod's jar, version step; level: its entries deflated at that zlib level (0: by a
    library no standard zlib level matches)."""
    out = io.BytesIO()
    kind = zipfile.ZIP_STORED if level is None else zipfile.ZIP_DEFLATED
    with zipfile.ZipFile(out, 'w') as z:
        for i in range(3):
            z.writestr(zipfile.ZipInfo(f'example/C{i}.class', (2026, 1, 2, 3, 4, 6)), b'class %d ' % i * (200 + step),
                       compress_type=kind, compresslevel=level)
    return out.getvalue()


# The edge cases' store: without the rolling read (java-engine.md), which marks a 24th of the
# bytes to be read again at each backup, there most of the small files, so that payloads
# change only where the files do.
EDGE_JVM = ['-Ddragonbackup.rereadEvery=0']


def run(*args, jvm=()):
    proc = subprocess.run([*java_command(jvm), '-q', *map(str, args)], capture_output=True, text=True, env=java_env())
    if proc.returncode != 0:
        raise SystemExit(f'store_layout: {args[0]} failed ({proc.returncode}):\n{proc.stdout}{proc.stderr}')


def mirror_skips(store, path):
    """Whether a mirror leaves out a store's path: a status file of a run that succeeded, or a
    progress file (MirrorSync keeps only failed runs' status files, as the mod does), and
    how far the check of the store itself is."""
    if path == 'private/store-check.json':
        return True
    if not path.startswith('private/logs/notify/'):
        return False
    name = path.rsplit('/', 1)[-1]
    if not name.startswith('dragonbackup_notify_') or not name.endswith('.json'):
        return True
    try:
        return json.loads((store / path).read_text()).get('status') == 'success'
    except (OSError, ValueError, AttributeError):
        return False


def make_stores(work: Path) -> dict:
    """The ordinary sample: a server game folder with a split world (world, world_nether), a
    mod jar, a config and a log, backed up three times as the mods do (mod-backup from a
    copy, with the environment, then mod-mirror), with a note, a deleted snapshot and a
    mirror check between."""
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
            '--mod-loader', 'fabric', '--mod-version', '1.0.0', '--mod-minecraft-version', '1.21.11',
            *(['--initiated-by', 'schedule'] if step < 2 else
              ['--initiated-by', 'player', '--initiated-by-name', 'Player', '--initiated-by-uuid', '0e8b1e9c-1f2a-4c3b-9d4e-5f6a7b8c9d0e']))
        mirror_args = ['mod-mirror', '--store-path', backups / 'world', '--environment-store-path',
                       backups / '_environments' / 'server', '--mirror', mirror]
        if step == 1:
            run('--store', backups / 'world', 'note', '1', 'A note')
            run('--store', backups / 'world', 'delete', '1')
        if step == 2:
            # All of the mirror checked in one sync: a pass ends, so mirror_verified is written too.
            mirror_args += ['--check-every', '1']
        mirror_args += ['--check-store-every', '24']
        run(*mirror_args)
    shutil.rmtree(work / 'copy')
    world_store, env_store = backups / 'world', backups / '_environments' / 'server'
    # PATHS says each mirror is its store but for some status files: so it must be.
    for store, copy in ((world_store, mirror / 'world'), (env_store, mirror / '_environments' / 'server')):
        mine = {p for p in tree_paths(store, '', {}) if not mirror_skips(store, p)}
        theirs = set(tree_paths(copy, '', {}))
        if mine != theirs:
            raise SystemExit(f'store_layout: the mirror of {store.name} is not the same: only in the store '
                             f'{sorted(mine - theirs)}, only in the mirror {sorted(theirs - mine)}')
    return {
        'stores': [('world', world_store), ('private section', world_store / 'private' / 'store'),
                   ('environment', env_store), ('private section', env_store / 'private' / 'store'),
                   ('mirror', mirror / 'world'), ('mirror', mirror / '_environments' / 'server')],
        'folders': [(backups, 'dragon_backups/'), (mirror, '<mirror>/')],
        'names': {'world': '<world>', 'server': '<game folder>'},
    }


def terrain_chunk(later=0):
    """A terrain chunk of the corpus as the engine compresses it; later: saved again that many
    ticks later (LastUpdate and InhabitedTime changed, nothing else)."""
    for path in sorted((CORPUS / 'series').glob('region_*.0.bin')):
        name, root = parse_nbt(decompress_chunk_blob(path.read_bytes()), compressed=False)
        if 'LastUpdate' in root and 'InhabitedTime' in root:
            root['LastUpdate'] = Long(root['LastUpdate'] + later)
            root['InhabitedTime'] = Long(root['InhabitedTime'] + later)
            return engine_reproducible_chunk(serialize_nbt(name, root, compress=False), 2)
    raise SystemExit('store_layout: no terrain chunk in the corpus')


def write_region(path: Path, chunks: dict):
    writer = RegionFileWriter(path)
    for (x, z), blob in chunks.items():
        writer.add_chunk(x, z, blob, timestamp=1700000000)
    writer.finalize()


def make_edge_cases(work: Path, observe_sample) -> dict:
    """The edge cases (CASES), one step each on a second store, observe_sample(sample, case)
    after each; returns the sample (its stores and folders)."""
    game = work / 'game'
    world = game / 'saves' / 'edge'
    backups = game / 'dragon_backups'
    store, env, imported, mirror = backups / 'edge', backups / '_environments' / 'game', backups / 'imported', work / 'mirror'
    sample = {
        'stores': [('world', store), ('private section', store / 'private' / 'store'),
                   ('environment', env), ('private section', env / 'private' / 'store'),
                   ('world', imported), ('private section', imported / 'private' / 'store'),
                   ('mirror', mirror / 'edge'), ('mirror', mirror / '_environments' / 'game')],
        'folders': [(backups, 'dragon_backups/'), (mirror, '<mirror>/')],
        'names': {'edge': '<world>', 'imported': '<world>', 'game': '<game folder>'},
    }
    data = world / 'data'
    observe = lambda case: observe_sample(sample, case)  # noqa: E731
    fixed = (1700000000 * 10 ** 9,) * 2

    def put(path: Path, content: bytes):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content)

    started = time.time() - 2
    steps = []

    def settle():
        """Files written since the last backup get a time of their own, an hour after the last:
        files saved just now are read again by every backup (as they might still change), which
        a game's files, older, are not."""
        steps.append(1700000000 + 3600 * len(steps))
        for p in game.rglob('*'):
            if p.is_file() and not p.is_symlink() and backups not in p.parents and p.stat().st_mtime > started:
                os.utime(p, (steps[-1], steps[-1]))

    def backup(label, *extra, environment=True):
        settle()
        run('--store', store, 'backup', world,
            *(['--environment', game] if environment else ['--no-environment']), *extra, jvm=EDGE_JVM)
        observe(label)

    write_world(world, 0)
    write_region(world / 'region' / 'r.1.0.mca', {(0, 0): terrain_chunk()})
    write_region(world / 'DIM-1' / 'region' / 'r.0.0.mca', {(0, 0): terrain_chunk()})
    put(world / 'logs' / 'old.log', ''.join(f'[00:00:00] line {i}\n' for i in range(60000)).encode())
    put(data / 'gone.txt', b'gone\n')
    put(data / 'locked.dat', b'locked\n')
    put(world / 'region' / 'r.2.0.mca', bytes(8192))  # a region file with no chunks
    for i in range(300):  # as worlds have: a full payload large enough for deltas to pay
        put(data / 'many' / f'{i:03}.txt', b'%d\n' % i)
    put(data / 'same-time.txt', b'one\n')
    os.utime(data / 'same-time.txt', ns=fixed)
    put(game / 'mods' / 'example.jar', jar(0, 6))
    put(game / 'mods' / 'other.jar', jar(0, 0))
    put(game / 'config' / 'example.cfg', b'step=0\n')
    backup('backup')
    backup('named, with a note', '-n', 'A name', '--note', 'A note')
    blob = terrain_chunk(1)
    # In the region file: a length of 1 and the compression byte, flagged; the rest in the .mcc file.
    write_region(world / 'region' / 'r.3.0.mca', {(0, 0): b'\x00\x00\x00\x01' + bytes([blob[4] | EXTERNAL_CHUNK_FLAG])})
    put(world / 'region' / 'c.96.0.mcc', blob[5:])
    backup('chunk in a .mcc file')
    with open(data / 'large.bin', 'wb') as f:
        f.truncate(56 << 20)
        f.seek(56 << 20)
        f.write(random.Random(0).randbytes(8 << 20))  # one part deflate cannot make smaller
    backup('file of 64 MiB')
    put(data / 'a.dat', bytes(range(256)) * 32)
    put(data / 'b.dat', bytes(range(256)) * 32)
    backup('two files alike')
    os.symlink('level.dat', world / 'link.dat')
    (world / 'empty').mkdir()
    backup('link and empty folder')
    put(data / 'locked.dat', b'changed\n')  # read again, as it changed
    (data / 'locked.dat').chmod(0)  # until it is deleted below, unread
    backup('file not readable')
    write_world(world, 1)  # its logs/latest.log grows
    (world / 'logs' / 'old.log').rename(world / 'logs' / 'old-1.log')
    with open(world / 'logs' / 'old-1.log', 'a') as f:
        f.write('[00:00:01] more\n')
    backup('logs grown and renamed')
    write_region(world / 'region' / 'r.1.0.mca', {(0, 0): terrain_chunk(5)})
    backup('chunk saved again')
    (world / 'dimensions' / 'minecraft' / 'the_nether').mkdir(parents=True)
    (world / 'DIM-1' / 'region').rename(world / 'dimensions' / 'minecraft' / 'the_nether' / 'region')
    (world / 'DIM-1').rmdir()
    backup('region file moved')
    put(data / 'same-time.txt', b'two\n')
    os.utime(data / 'same-time.txt', ns=fixed)
    backup('file changed, time kept', '--read-all')
    level = world / 'level.dat'
    name, root = parse_nbt(level.read_bytes())
    root['Data']['Time'] = Long(root['Data']['Time'] + 1)
    level.write_bytes(serialize_nbt(name, root, compress=True))
    backup('NBT file changed')
    for path in (data / 'gone.txt', world / 'logs' / 'latest.log', world / 'region' / 'r.2.0.mca', data / 'locked.dat'):
        path.unlink()
    backup('files deleted')
    backup('chunk range', '--from', '0,0', '--to', '0,0', environment=False)
    # A backup cut off before its snapshot was written: its rows stay, its files do not.
    put(world / 'level.dat', (CORPUS / 'files' / '0_level.dat').read_bytes())
    settle()
    run('--store', store, 'backup', world, '--no-environment', jvm=EDGE_JVM)
    summary = sorted((store / 'snapshots').glob('*.json'))[-1]
    (store / 'snapshots' / json.loads(summary.read_text(encoding='utf-8'))['payload_file']).unlink()
    summary.unlink()
    unhold(store, int(summary.stem.rsplit('_', 1)[1]))
    put(world / 'level.dat', (CORPUS / 'files' / '1_level.dat').read_bytes())
    backup('cut-off backup kept', '--keep-cut-off', environment=False)
    run('--store', store, 'remove', '--path', 'data/b.dat', '--note', 'Why', jvm=EDGE_JVM)
    observe('paths removed')
    run('--store', store, 'rewrite', 'line 1', 'LINE 1', '--note', 'Why', jvm=EDGE_JVM)
    observe('text rewritten')
    run('--store', env, 'recompress-jars', jvm=EDGE_JVM)
    observe('jar entries recompressed')
    run('--store', env, 'remove', '--path', 'mods/other.jar', jvm=EDGE_JVM)
    observe('jar removed')
    run('--store', store, 'recover', '--force', jvm=EDGE_JVM)
    observe('recover')
    run('mod-mirror', '--store-path', store, '--environment-store-path', env, '--mirror', mirror, jvm=EDGE_JVM)
    observe('mirror')
    sources = work / 'sources'
    sources.mkdir()
    with zipfile.ZipFile(sources / 'a.zip', 'w') as z:
        for p in sorted(world.rglob('*')):
            if p.is_file() and not p.is_symlink() and p.name != 'large.bin':
                z.write(p, 'edge/' + p.relative_to(world).as_posix())
    whole = (sources / 'a.zip').read_bytes()
    (sources / 'b.zip').write_bytes(whole[:len(whole) * 2 // 3])
    run('--store', imported, 'import', sources / 'a.zip', sources / 'b.zip', '--sort', 'given', jvm=EDGE_JVM)
    observe('import of a cut-off zip')
    return sample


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


def key_constants():
    """{key: constant name} of the snapshot and store_meta keys the engine names (and the
    metadata kept private, PrivateData.KEYS)."""
    out = {}
    for path in KEY_SOURCES:
        for name, value in re.findall(r'static final String (\w*KEY|READ_ALL_NEXT) = "([^"]+)";', path.read_text(encoding='utf-8')):
            out[value] = f'{path.stem}.{name}'
    text = (ENGINE / 'store/PrivateData.java').read_text(encoding='utf-8')
    for value in re.findall(r'"(\w+)"', re.search(r'List<String> KEYS = (.*?);', text, re.S).group(1)):
        out.setdefault(value, 'PrivateData.KEYS')
    return out


def javadoc_notes():
    """{key: its description} from the comments on Manifests.java's key constants."""
    out = {}
    text = MANIFESTS_JAVA.read_text(encoding='utf-8')
    for name, value in re.findall(r'public static final String (\w+KEY) = "([^"]+)";', text):
        out['#' + name] = value  # for the names in the comments
    for doc, value in re.findall(r'/\*\*((?:(?!\*/).)*)\*/\s*public static final String \w+KEY = "([^"]+)";', text, re.S):
        doc = ' '.join(line.strip().lstrip('*').strip() for line in doc.splitlines()).strip()
        doc = re.sub(r'\{@(?:link|code) #?([^}]*)\}', r'\1', doc).replace('&lt;', '<').replace('&gt;', '>')
        out[value] = doc
    return out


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


def shown_once(path: str) -> bool:
    """A mirror's and the environment store's files repeat the world store's: shown once."""
    return not re.match(r'(dragon_backups/_environments/[^/]+|<mirror>/<world>|<mirror>/_environments/[^/]+)/.', path)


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


def form(value) -> str:
    """A reference's form: its numbers as N."""
    if value is None:
        return 'null'
    if isinstance(value, bool):
        return str(value).lower()
    if isinstance(value, int):
        return 'N'
    if isinstance(value, str):
        return re.sub(r'\d+', 'N', value)
    return type(value).__name__


def walk(obj, ns: str, prefix: str, items: set):
    """Adds "ns|dotted.key" for each key (lists of objects as key[]), "key|name" for the check
    of the engine's keys; stats are one item."""
    if isinstance(obj, dict):
        for k, v in obj.items():
            items.add('key|' + k)
            name = DATA_KEYS.get(f'{ns}|{prefix}', k)
            key = f'{prefix}.{name}' if prefix else name
            if ns == 'summary' and key.startswith('stats.'):
                items.add('summary|stats.*')
                walk(v, 'stats', key, items)
                continue
            if ns != 'stats':
                items.add(f'{ns}|{key}')
            walk(v, ns, key, items)
    elif isinstance(obj, list):
        for x in obj:
            walk(x, ns, prefix + '[]', items)


def payload_items(payload: dict, items: set):
    for k in payload:
        items.add('payload|' + k)
        items.add('key|' + k)
    for path, entry in (payload.get('regions') or {}).items():
        if entry is None:
            items.add('form|region entry|null')
            continue
        for k, v in entry.items():
            if XZ.match(k):
                items.add('payload|regions.<path>.<x>,<z>')
                items.add('form|chunk|' + form(v))
            else:
                items.add('payload|regions.<path>.' + k)
                items.add('key|' + k)
                if v is None:
                    items.add('form|region key|null')
    for path, entry in (payload.get('other_files') or {}).items():
        if path.startswith('.dragonbackup-partial/'):
            items.add('form|file path|.dragonbackup-partial/<path>')
        if entry is None:
            items.add('form|file entry|null')
        elif isinstance(entry, dict):
            if '_error' in entry:
                items.add('form|file entry|{"_error": …}')
            elif 'ref' in entry:
                items.add('form|file entry|{"ref": …}')
                items.add('form|file|' + form(entry['ref']))
            for k in entry:
                items.add('payload|other_files.<path>.' + k)
                items.add('key|' + k)
        else:
            if not str(entry).startswith('R'):
                items.add('form|file entry|a reference alone')
            items.add('form|file|' + form(entry))


def leb128(data: bytes, at: int):
    value = shift = 0
    while True:
        b = data[at]
        at += 1
        value |= (b & 0x7F) << shift
        shift += 7
        if b < 0x80:
            return value, at


def jar_entry_forms(meta: bytes):
    """The forms of a jar group's entries (JarGroups.Meta.encode)."""
    d = zlib.decompress(meta, -15)
    count, at = leb128(d, 0)
    forms = d[at:at + count]
    at += count
    for _ in range(2 * count):
        _, at = leb128(d, at)
    at += 12 * count
    for f in forms:
        base, at = leb128(d, at)
        yield 'diff' if base else JAR_FORMS.get(f, 'level')


def row_items(store: Path, items: set):
    conn = connect(store)
    try:
        for is_diff, encoding, parts, tag in conn.execute('SELECT DISTINCT is_diff, encoding, parts > 0, hex(substr(data, 1, 1)) FROM files'):
            if is_diff:
                items.add('row|files|diff, ' + {'03': 'append', '04': 'append to another file'}.get(tag, 'NBT'))
            else:
                items.add(f'row|files|whole, encoding {encoding}' + (', in parts' if parts else ''))
        for (is_diff,) in conn.execute('SELECT DISTINCT is_diff FROM chunks'):
            items.add('row|chunks|' + ('diff' if is_diff else 'whole'))
        for (encoding,) in conn.execute('SELECT DISTINCT encoding FROM file_parts'):
            items.add(f'row|file_parts|encoding {encoding}')
        for (meta,) in conn.execute('SELECT meta FROM jar_groups'):
            items.update('row|jar_groups|' + f for f in jar_entry_forms(meta))
        for table in ('regions', 'region_timestamps', 'chunk_volatile'):
            if conn.execute(f'SELECT 1 FROM {table} LIMIT 1').fetchone():
                items.add(f'row|{table}|row')
        for (key,) in conn.execute('SELECT key FROM store_meta'):
            items.add('meta|' + key)
            items.add('key|' + key)
    finally:
        conn.close()


def store_items(store: Path) -> set:
    """What a store shows: keys, forms and rows (see walk)."""
    items = set()
    for path in (store / 'snapshots').glob('*.json'):
        summary = json.loads(path.read_text(encoding='utf-8'))
        walk(summary, 'summary', '', items)
        if Path(summary.get('payload_file', '')).name.split('.')[0] != path.stem:
            items.add('form|summary|payload of an earlier snapshot')
    for path in (store / 'snapshots' / 'payloads').glob('*.gz'):
        payload_items(json.loads(gzip.decompress(path.read_bytes())), items)
    for path in (store / 'private' / 'snapshots').glob('*.json'):
        walk(json.loads(path.read_text(encoding='utf-8')), 'private', '', items)
    row_items(store, items)
    return items


class Seen:
    """Each item, the kinds of store showing it, and the edge case that first did (None: the
    ordinary sample)."""

    def __init__(self):
        self.items = {}

    def observe(self, sample: dict, case):
        for kind, store in sample['stores']:
            if (store / 'store.db').exists():
                for item in store_items(store):
                    self.items.setdefault(item, [set(), case])[0].add(kind)
        for root, prefix in sample['folders']:
            for path in tree_paths(root, prefix, sample['names']):
                self.items.setdefault('path|' + path, [set(), case])

    def of(self, ns: str) -> dict:
        """{name: (kinds, case)} of one kind of item."""
        return {k[len(ns) + 1:]: tuple(v) for k, v in self.items.items() if k.startswith(ns + '|')}


def marks(kinds):
    return ' | '.join('✓' if k in kinds else '' for k in KINDS)


def describe(ns: str, key: str, notes: dict):
    """NOTES, else the first sentence of the comment on the engine's constant for the key's
    last part (with the format it came with); None if neither."""
    if f'{ns}|{key}' in NOTES:
        return NOTES[f'{ns}|{key}']
    doc = notes.get(key.rsplit('.', 1)[-1])
    if doc is None:
        return None
    m = re.match(r'Store format (\d+)\.\s*', doc)
    if m:
        doc = doc[m.end():]
    doc = re.sub(r'^(Top level|Metadata|Metadata, in the snapshot\'s private data): ', '', doc)
    first = re.split(r'(?<=\.)\s+', doc, maxsplit=1)[0].rstrip('.')
    first = re.sub(r'\b[A-Z_]+_KEY\b', lambda k: notes.get('#' + k.group(0), k.group(0)), first)
    if not re.match(r'[A-Z0-9_-]{2,}\b', first):  # not an acronym such as XXH3-64
        first = first[0].lower() + first[1:]
    return first + (f' (format {m.group(1)})' if m else '')


def render(main: dict, seen: Seen, samples: list) -> str:
    tables = schema(main['stores'][0][1])
    problems = check_schema(tables)
    for sample in samples:
        for kind, store in sample['stores']:
            if (store / 'store.db').exists() and [(n, c) for n, c, _ in schema(store)] != [(n, c) for n, c, _ in tables]:
                problems.append(f'{store.name} ({kind}) has other tables or columns than the world store')
    sources = '\n'.join(p.read_text(encoding='utf-8') for p in ENGINE_SOURCES.rglob('*.java'))
    meta = seen.of('meta')
    problems += [f'store_meta key {k}: describe it in META' for k in sorted(set(meta) - set(META))]
    problems += [f'store_meta key {k}: described in META but not in the engine' for k in META
                 if f'"{k}"' not in sources and f"'{k}'" not in sources]
    paths = seen.of('path')
    problems += [f'{p}: describe it in PATHS' for p in sorted(paths) if shown_once(p) and p not in PATHS]
    problems += [f'{p}: described in PATHS but not in the sample folders' for p in PATHS if p not in paths]
    for ns, described in (('form', FORMS), ('row', ROWS)):
        found = seen.of(ns)
        problems += [f'{ns} {f}: describe it in {ns.upper()}S' for f in sorted(set(found) - set(described))]
        problems += [f'{ns} {f}: described but not in the samples' for f in described if f not in found]
    problems += [f'form {f}: in the samples now' for f in FORMS_NOT_SHOWN if f in seen.of('form')]
    cases = {case for _, case in seen.items.values() if case}
    problems += [f'case {c}: describe it in CASES' for c in sorted(cases - set(CASES))]
    problems += [f'case {c}: in CASES but shows nothing new' for c in CASES if c not in cases]
    javadoc = javadoc_notes()
    for ns in ('summary', 'payload', 'private'):
        problems += [f'{ns} key {k}: describe it in NOTES' for k in seen.of(ns) if describe(ns, k, javadoc) is None]
    problems += [f'NOTES {k}: not in the samples' for k in NOTES if k not in seen.items]
    constants = key_constants()
    keys = set(seen.of('key'))
    for key, constant in sorted(constants.items()):
        if key not in keys and key not in NOT_SHOWN:
            problems.append(f'{constant} ("{key}"): in no sample: add a case, or say why in NOT_SHOWN')
    problems += [f'NOT_SHOWN {k}: in the samples now' for k in NOT_SHOWN if k in keys]
    problems += [f'NOT_SHOWN {k}: not a key the engine names' for k in NOT_SHOWN if k not in constants]
    if problems:
        raise SystemExit('store_layout: tools/store_layout.py does not match the stores:\n  ' + '\n  '.join(problems))
    history = format_history()
    order = {case: i for i, case in enumerate([None, *CASES])}

    out = []
    w = out.append

    def case_note(case):
        return case or ''

    def key_table(ns):
        w(f'| Key | {" | ".join(KINDS)} | First in | What it is |')
        w(f'|---|{"---|" * len(KINDS)}---|---|')
        for key, (kinds, case) in sorted(seen.of(ns).items(), key=lambda kv: (order[kv[1][1]], kv[0])):
            w(f'| `{key}` | {marks(kinds)} | {case_note(case)} | {describe(ns, key, javadoc)} |')

    w('# Store layout')
    w('')
    w('<!-- Written by tools/store_layout.py: change that, not this page. -->')
    w('')
    w('For developers: what a store holds, in which format, and where. Made by')
    w('`tools/store_layout.py` from stores it backs up with the engine: an ordinary sample, a')
    w('server with a world split into `world` and `world_nether` and its game folder backed up')
    w('the way the mods do, with a mirror; and [the edge cases](#the-edge-cases), each a step on')
    w('a second store. "First in" names the edge case that first showed a key, form, row or')
    w('file; blank: the ordinary sample has it. ✓: a kind of store that has it in the samples.')
    w('Keys, forms and rows the engine has that no sample shows are listed with the reason.')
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
    w('### Row forms')
    w('')
    w('The forms rows take, by table (from `files.is_diff`, `files.encoding`, `files.parts` and')
    w("a diff's first byte; for jar entries, from each group's `meta`).")
    w('')
    w(f'| Table | Form | {" | ".join(KINDS)} | First in | What it is |')
    w(f'|---|---|{"---|" * len(KINDS)}---|---|')
    for key, (kinds, case) in sorted(seen.of('row').items(), key=lambda kv: list(ROWS).index(kv[0])):
        table, f = key.split('|', 1)
        w(f'| `{table}` | {f} | {marks(kinds)} | {case_note(case)} | {ROWS[key]} |')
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
    w('(`dragon_backups/_environments/<game folder>`) each have a **private section**')
    w('(`private/store`, a store of its own under the same snapshot numbers) for files the rules')
    w('keep private. A **mirror** is a whole copy of a store and its private section, kept by the')
    w('sync. The world and environment stores of one backup name each other in their snapshots.')
    w('')
    w('### store_meta keys')
    w('')
    w(f'| Key | {" | ".join(KINDS)} | First in | What it is |')
    w(f'|---|{"---|" * len(KINDS)}---|---|')
    for key, text in META.items():
        kinds, case = meta.get(key, (set(), None))
        w(f'| `{key}` | {marks(kinds)} | {case_note(case) if key in meta else "(not in the samples)"} | {text} |')
    w('')
    w('### Snapshot summaries')
    w('')
    w('`snapshots/<time>_<number>.json`. `stats.*` is about 90 counts, sizes and times; `[]`, each')
    w('object of a list.')
    w('')
    key_table('summary')
    w('')
    w('### Snapshot payloads')
    w('')
    w('`snapshots/payloads/<time>_<number>.payload.json.gz`: each region file (its chunks by')
    w('place, `_`-keys about the file) and each other file. A chunk or file names the version')
    w('that holds it (see [value forms](#value-forms)); the payload may be a delta against an')
    w('earlier full one.')
    w('')
    key_table('payload')
    w('')
    w('### Private snapshot data')
    w('')
    w('`private/snapshots/<time>_<number>.json`: what stays on this computer. A private section has')
    w('none of its own.')
    w('')
    key_table('private')
    w('')
    w('### Keys not in the samples')
    w('')
    w('Keys the engine names (its `*_KEY` constants) that no sample shows, and why.')
    w('')
    w('| Key | Constant | Why |')
    w('|---|---|---|')
    for key, why in NOT_SHOWN.items():
        w(f'| `{key}` | `{constants[key]}` | {why} |')
    w('')
    w('## Value forms')
    w('')
    w('How payloads name versions: a reference is a snapshot number N, or a string of them (shown')
    w('with each number as N). A version is read from the snapshot that stored it; a diff is')
    w('applied to its base, which may itself be a diff.')
    w('')
    w(f'| Where | Form | {" | ".join(KINDS)} | First in | What it is |')
    w(f'|---|---|{"---|" * len(KINDS)}---|---|')
    for key, (kinds, case) in sorted(seen.of('form').items(), key=lambda kv: list(FORMS).index(kv[0])):
        where, f = key.split('|', 1)
        w(f'| {where} | `{f}` | {marks(kinds)} | {case_note(case)} | {FORMS[key]} |')
    for key, (text, why) in FORMS_NOT_SHOWN.items():
        where, f = key.split('|', 1)
        w(f'| {where} | `{f}` | {marks(())} | (not in the samples: {why}) | {text} |')
    w('')
    w('## Folders')
    w('')
    w('The backup folder after backups by a mod, and a mirror folder. The environment store and')
    w("the mirrors have the world store's layout, with the differences noted. The mods' own")
    w('files, temporary copies and what restores keep are in')
    w('[files and folders](files.md).')
    w('')
    w('```text')
    out += render_tree(sorted(p for p, (_, case) in paths.items() if case is None and shown_once(p)))
    w('```')
    w('')
    w('Files only the edge cases made:')
    w('')
    w('| Path | First in | What it is |')
    w('|---|---|---|')
    for p, (_, case) in sorted(paths.items(), key=lambda kv: (order[kv[1][1]], kv[0])):
        if case is not None and shown_once(p) and PATHS[p]:
            w(f'| `{p}` | {case} | {PATHS[p]} |')
    w('')
    w('## The edge cases')
    w('')
    w('Steps on the second sample store, in this order: a world in a game folder, backed up')
    w('with the command-line tool with its environment, then edited, recovered, mirrored, and')
    w('a second world store imported. Its backups run without the rolling read (java-engine.md),')
    w('which would mark most of its small files to be read again at every backup, so that its')
    w('payloads change only where the files do (and are deltas).')
    w('')
    w('| Case | What it does |')
    w('|---|---|')
    for case, text in CASES.items():
        w(f'| {case} | {text} |')
    w('')
    return '\n'.join(out)


def generate() -> str:
    with tempfile.TemporaryDirectory(prefix='store-layout-') as tmp:
        seen = Seen()
        main = make_stores(Path(tmp) / 'main')
        seen.observe(main, None)
        edge = make_edge_cases(Path(tmp) / 'edge', seen.observe)
        return render(main, seen, [main, edge])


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
