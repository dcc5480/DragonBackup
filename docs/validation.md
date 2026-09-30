# Backup Validation and Verification

Restores are **byte-exact**: every chunk's NBT, every region timestamp table, and every other file comes back exactly as it was backed up. This document explains what that guarantee covers, how it is enforced while backing up, and the two ways to check it afterwards.

## What "byte-exact" means

| Data | Guarantee |
|------|-----------|
| Region chunks (`.mca`) | Uncompressed NBT bytes are identical: tag types, compound key order, list element types, float bit patterns, and string bytes. For zlib chunks (the default) the compressed bytes match too, because chunks are recompressed the way Minecraft does it (zlib level 6). LZ4 chunks (`region-file-compression=lz4`) restore NBT-exact, but their compressed bytes differ because lz4-java's compressor makes different choices than the C library. |
| Region timestamp tables | Identical, including timestamps Minecraft leaves behind for deleted chunks. |
| Empty region files | Recreated (zero-byte or header-only files). |
| NBT files (`level.dat`, `playerdata/*.dat`, ...) | Identical file bytes, including the compression container (Java-style gzip with its original header, zlib, or uncompressed) and the root tag name. |
| All other files | Identical file bytes. |

Region files are not byte-identical as whole files: a restore writes chunks into fresh sectors, so sector layout and leftover bytes in unused sectors differ. Minecraft only reads chunks through the location table, so this has no effect on the world.

Files the backup deliberately skips (such as `session.lock`, `.DS_Store`, and anything matched by `.mcbackupignore`) are not restored.

## How it is enforced during backup

1. **Exact change detection.** A chunk or file is "unchanged" only when its bytes equal the previously stored version (compressed bytes first, then uncompressed NBT for chunks). Anything else is stored as a new version.
2. **Verify-on-write.** Every diff is serialized, deserialized, and applied to its base exactly the way a restore will do it, and the result must equal the new bytes. If it does not, the full version is stored instead of the diff. The outcome counts are recorded in each snapshot manifest under `stats.diff_verify`:
   - `verified`: diffs that reproduced the new version exactly
   - `mismatch`: diffs rejected because they did not (the full version was stored)
   - `unsupported`: chunks whose compression cannot be rebuilt exactly (for example LZ4), always stored in full
   - `error`: diffs that raised an error (the full version was stored)

   A non-zero `mismatch` count is not data loss, but it points at a case the diff engine does not handle yet and is worth reporting.
3. **Content hashes.** Each stored chunk version records a 64-bit hash of its uncompressed NBT, and each stored file version a hash of its bytes (column `content_hash` in `store.db`). Hashes are stored once per stored version, not per snapshot, so they add 8 bytes per changed chunk or file.

## Checking a snapshot against the world: `validate`

```bash
python -m mcbackup --store <store> validate <snapshot> <world>
```

`validate` answers: *does this snapshot reproduce this world?* It is what the mod runs after each backup, against the temporary world copy.

- **Region fast path.** If a region file's size and full-file hash equal those recorded in the manifest, the region is identical to what was backed up and is accepted without rebuilding chunks.
- **Chunk path.** Otherwise every chunk is rebuilt from the store and compared byte for byte with the world's chunk. It also reports chunks that exist on only one side, a missing region file, and timestamp table differences.
- **Files.** Every file is compared byte for byte. When an NBT file differs, the report says whether only the compression differs or which NBT paths differ.

The fast path proves the *world* still matches what was backed up; it does not re-read the store. To check the store itself, use `verify --deep`.

## Checking the store on its own: `verify --deep`

```bash
python -m mcbackup --store <store> verify <snapshot> --deep
python -m mcbackup --store <store> verify all --deep
```

`verify --deep` needs no source world. It rebuilds every chunk and file version a snapshot references (following diff chains) and compares each with the content hash recorded when it was backed up. It detects corrupted store data, broken diff chains, and restore bugs. With `all`, each stored version is rebuilt once even if many snapshots reference it.

Without `--deep`, `verify` only checks that every referenced version exists in the store.

Stores written before content hashes existed report those versions as "without hash" rather than failing.

## Checking a restored world by hand

`tools/compare_worlds.py` compares two directories at the same level the guarantee covers (chunk NBT, timestamp tables, file bytes):

```bash
python3 tools/compare_worlds.py <original world> <restored world>
```

## Why exact instead of semantic

Earlier versions compared worlds "semantically" by decoding both sides with the same canonicalization code and comparing the results. Because both sides went through the same code, any bug in that code was invisible to validation. Two real examples passed validation while producing broken worlds: restored 1.21.11 chunks with block arrays of the wrong length, and restored 1.14 chunks whose integer and float tags had changed type. Byte comparison does not depend on any of the code it is checking, and it is also faster.
