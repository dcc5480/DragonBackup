# Backup Validation and Verification

Restores are **byte-exact**: every chunk's NBT, every region timestamp table, and every other file comes back exactly as it was backed up. This document explains what that guarantee covers, how it is enforced while backing up, and the two ways to check it afterwards.

## What "byte-exact" means

| Data | Guarantee |
|------|-----------|
| Region chunks (`.mca`) | Uncompressed NBT bytes are identical: tag types, compound key order, list element types, float bit patterns, and string bytes. Chunks stored in full come back with their original compressed bytes. Chunks rebuilt from diffs are recompressed the way Minecraft does it; see [Compressed bytes](#compressed-bytes). |
| Region timestamp tables | Identical, including timestamps Minecraft leaves behind for deleted chunks. |
| Empty region files | Recreated (zero-byte or header-only files). |
| NBT files (`level.dat`, `playerdata/*.dat`, ...) | Identical file bytes, including the compression container (Java-style gzip with its original header, zlib, or uncompressed) and the root tag name. |
| All other files | Identical file bytes. |

### Compressed bytes

A restored chunk that was stored as a diff is recompressed, and its compressed bytes match the original whenever the restore uses the same compressor as the game that wrote it:

- **zlib** (the default): Java's zlib at level 6. On sample worlds from Minecraft 1.2 to 1.21, including a Linux server world, 100% of about 22,000 recompressed chunks matched byte for byte. A game running on a differently built zlib (for example zlib-ng) can write other, equally valid bytes.
- **LZ4** (`region-file-compression=lz4`, 1.20.5+): the Java engine reproduces lz4-java's pure-Java compressor, which Minecraft servers use. It matched every sample chunk and 3,000 fuzzed inputs. Clients that load lz4-java's native library produced different bytes for 2 of 12 sample chunks. The Python engine uses the LZ4 C library and matches the native output instead.

The NBT is exact either way, and Minecraft reads either form.

Region files are not byte-identical as whole files: a restore writes chunks into fresh sectors, so sector layout and leftover bytes in unused sectors differ. Minecraft only reads chunks through the location table, so this has no effect on the world.

Files the backup deliberately skips (such as `session.lock`, `.DS_Store`, and anything matched by `.mcbackupignore`) are not restored.

## How it is enforced during backup

1. **Change detection.** A chunk is "unchanged" when its uncompressed NBT has the same 64-bit content hash as the version the previous snapshot references; a file, when its bytes do. Anything else is stored as a new version.
2. **Verify-on-write.** Every diff is serialized, deserialized, and applied to its base exactly the way a restore will do it, and the result must equal the new bytes. If it does not, the full version is stored instead of the diff. The outcome counts are recorded in each snapshot manifest under `stats.diff_verify`:
   - `verified`: diffs that reproduced the new version exactly
   - `mismatch`: diffs rejected because they did not (the full version was stored)
   - `unsupported`: chunks whose compression cannot be rebuilt (custom compression types), always stored in full
   - `error`: diffs that raised an error (the full version was stored)

   A non-zero `mismatch` count is not data loss, but it points at a case the diff engine does not handle yet and is worth reporting.
3. **Content hashes.** Each stored chunk version records a 64-bit hash of its uncompressed NBT, and each stored file version a hash of its bytes (column `content_hash` in `store.db`). Hashes are stored once per stored version, not per snapshot, so they add 8 bytes per changed chunk or file.

## Checking a snapshot against the world: `validate`

```bash
core/mcbackup --store <store> validate <snapshot> <world> [--full-validate]
python -m mcbackup --store <store> validate <snapshot> <world>
```

`validate` answers: *does this snapshot reproduce this world?* The mods run it after every backup, against the temporary world copy they just backed up.

Java engine (the mods' default):
- **New versions** (everything the snapshot itself wrote) are read back from the store and compared with the world: stored chunks byte for byte, diff chains by rebuilding the uncompressed NBT.
- **Carried-over versions** (unchanged since an earlier snapshot) are compared through their recorded content hash. They were validated when they were written.
- **Region fast path.** A region file whose size and hash equal the manifest's, and that holds no new versions, is accepted without reading its chunks.
- **Files** are compared byte for byte.
- `--full-validate` rebuilds carried-over versions too.

The Python engine rebuilds every chunk outside the region fast path.

## How the checks relate

| Check | When | What it catches |
|---|---|---|
| Verify-on-write | Each diff, before it is stored | A diff that would not rebuild its chunk exactly (the full chunk is stored instead). |
| `validate` | After each mod backup | Anything between the diff engine and the store: a row written under the wrong key, a wrong manifest reference, a chain that does not rebuild, a missing chunk or file. |
| `verify --deep` | On demand (store only) | Store corruption and broken chains, in any snapshot. |

Verify-on-write runs on the diff in memory, before anything is written. Validation reads the snapshot back from the store, so it checks the whole write path. The two overlap on purpose. Full validation adds little: carried-over versions were validated when first written, and `verify --deep` rechecks stored data. That is why it is off by default.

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
