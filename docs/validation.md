# Backup Validation and Verification

Restores are **byte-exact**: every chunk's NBT, every region timestamp table, and every other file comes back exactly as it was backed up. This document explains what that guarantee covers, how it is enforced while backing up, and the two ways to check it afterwards.

## What "byte-exact" means

| Data | Guarantee |
|------|-----------|
| Region chunks (`.mca`) | Uncompressed NBT bytes are identical: tag types, compound key order, list element types, float bit patterns, and string bytes. Chunks stored in full come back with their original compressed bytes. Chunks rebuilt from diffs are recompressed the way Minecraft does it; see [Compressed bytes](#compressed-bytes). |
| Region timestamp tables | Identical, including timestamps Minecraft leaves behind for deleted chunks. |
| Empty region files | Header-only files are recreated. Region files too short to hold a chunk (under 8 KiB, for example left by a crash) are backed up as ordinary files and come back byte for byte. |
| Damaged region files | A region file with a chunk cut off (for example by a crash or an incomplete copy) is backed up as an ordinary file, with a warning, and comes back byte for byte. Minecraft skips the chunks it cannot read either way. |
| NBT files (`level.dat`, `playerdata/*.dat`, ...) | Identical file bytes, including the compression container (Java-style gzip with its original header, zlib, or uncompressed) and the root tag name. |
| Jars (stored by entries, format 13) | Identical file bytes, on any machine: entries are recompressed by the engine's own deflate, or kept compressed if it cannot write them. |
| All other files | Identical file bytes. |

### Compressed bytes

A restored chunk that was stored as a diff, or kept as its stored version with re-saved `LastUpdate`/`InhabitedTime`, is recompressed, and its compressed bytes match the original whenever the restore uses the same compressor as the game that wrote it:

- **zlib** (the default): Java's zlib at level 6. On sample worlds from Minecraft 1.2 to 1.21, including a Linux server world, 100% of about 22,000 recompressed chunks matched byte for byte. A game running on a differently built zlib (for example zlib-ng) can write other, equally valid bytes. A restore on a Java whose zlib is built that way uses the engine's own port of standard zlib (`ExactDeflate`, about 1.2 times as slow) instead, so it gives the same bytes on any machine. Where that Java's own zlib wrote the chunks (its game did), the backup notices and records it with the diffs, and restores use that zlib for them, which gives their bytes back on that machine.
- **LZ4** (`region-file-compression=lz4`, 1.20.5+): the engine reproduces both of lz4-java's compressors: its pure-Java one, which Minecraft servers use, and its native library (the LZ4 C library), which a client may load. The two differ only in where a block's last match may start, which changed 2 of the 12 sample chunks. Each matched lz4-java 1.8.0 and 1.10.1 (on arm64 and x86-64) on every sample chunk and about 750 generated inputs. A backup checks every changed LZ4 chunk (LZ4 compresses quickly) and records with its diff which compressor wrote it, so LZ4 chunks restore byte for byte from either.

The NBT is exact either way, and Minecraft reads either form. Which zlib wrote the chunks is the server's doing, not each chunk's, so a backup recompresses its first 64 changed chunks and one in 64 after that (recompressing a chunk takes about 1.4 times as long as diffing it, measured on the test corpus). If one does not give its own bytes back, the chunks are still stored as diffs, the backup's log gets one warning, and the snapshot's `stats.diff_verify.compressed_differently` is `true`: restoring gives back the same chunk data, compressed by Java's zlib, which the game reads as before. A chunk saved with another compression type than its previous version (after switching `region-file-compression`) is a diff too: each diff row records the compression type the restore writes.

Region files are not byte-identical as whole files: a restore writes chunks into fresh sectors, so sector layout and leftover bytes in unused sectors differ. Minecraft only reads chunks through the location table, so this has no effect on the world.

Files the backup deliberately skips (`session.lock`, `.DS_Store`, `Thumbs.db`, `desktop.ini` and names starting with `._` always, and anything the ignore rules match) are not restored.

## How it is enforced during backup

1. **Change detection.** A chunk is "unchanged" when its compressed bytes have the same 64-bit hash as the version the previous snapshot references. Only if the bytes differ is the chunk decompressed and compared by its uncompressed NBT, so a chunk that was recompressed differently (another zlib build, or LZ4 from a client using the native library) is still unchanged. New chunks are stored without being decompressed at all. A file is unchanged when its bytes have the same hash. Anything else is stored as a new version.
2. **Verify-on-write.** Every diff is serialized, deserialized, and applied to its base exactly the way a restore will do it, and the result must equal the new bytes. If it does not, the full version is stored instead of the diff. The outcome counts are recorded in each snapshot manifest under `stats.diff_verify`:
   - `verified`: diffs that reproduced the new version exactly
   - `mismatch`: diffs rejected because they did not (the full version was stored)
   - `unsupported`: chunks whose compression cannot be rebuilt (custom compression types), always stored in full
   - `error`: diffs that raised an error (the full version was stored)
   - `compressed_differently`: `true` when a changed chunk did not compress again to its own bytes (see above)

   A non-zero `mismatch` count is not data loss, but it points at a case the diff engine does not handle yet and is worth reporting.
3. **Hashes.** Each stored version records one 64-bit hash, once per stored version rather than per snapshot (8 bytes per changed chunk or file):
   - full chunk versions: the hash of their compressed bytes, as stored (`blob_hash` in `store.db`);
   - diffs: the hash of the uncompressed NBT they rebuild (`content_hash`);
   - files: the hash of their bytes (`content_hash`).

   Stores written before format 3 hash full chunk versions by their uncompressed NBT; both kinds are read.

   A false "unchanged" needs a chunk's new hash to equal the hash of *that same chunk's* previous version by chance: about one in 2^64 per comparison. A world of a million chunks backed up hourly for a century makes under 10^12 comparisons, so the chance of any false match over that time is below one in ten million. Longer hashes would add bytes to every stored version for no practical gain.

Restores check every chunk or file rebuilt from diffs against its recorded hash and refuse to write one that does not match. Diffs (compressed with the built-in dictionary) carry no checksum of their own, so this is what catches a damaged diff during a restore. The error names the chunk and the stored versions it was rebuilt from, for example `chunk region/r.0.0.mca:3,7 v12: rebuilt from full v4 + diffs v8, v12 does not match the hash recorded for v12`, so the damaged rows can be found. Restores and `verify` write every affected chunk to the store's `logs/` folder and print the first 20.

## Checking a snapshot against the world: `validate`

```bash
java -jar <dragonbackup jar> --store <store> validate <snapshot> <world> [--full-validate]
```

`validate` answers: *does this snapshot reproduce this world?* The mods run it after every backup, against the temporary world copy they just backed up.

Java engine (the mods' default):
- **New versions** (everything the snapshot itself wrote) are read back from the store and compared with the world: stored chunks byte for byte, diff chains by rebuilding the uncompressed NBT.
- **Carried-over versions** (unchanged since an earlier snapshot) are compared through their recorded hash: full versions by the hash of the world's compressed bytes, without decompressing them, and diffs by the hash of the world's uncompressed NBT. They were validated when they were written.
- **Region fast path.** A region file whose size and hash equal the manifest's, and that holds no new versions, is accepted without reading its chunks.
- **Files** are compared byte for byte.
- **Not read again.** After a backup (`mod-backup`), the files and region files it did not read again, unchanged in size and modification time since the snapshot before (see [the engine notes](java-engine.md#files-not-read-again)), are not read by its validation either: their entries are the earlier snapshot's, validated then. A change that keeps both size and time is then backed up when the file's turn comes in the rolling read (within 24 backups), with `--read-all` (`readAllFiles`), or after a validation fails.
- `--full-validate` rebuilds carried-over versions too, and reads every file.


## How the checks relate

| Check | When | What it catches |
|---|---|---|
| Verify-on-write | Each diff, before it is stored | A diff that would not rebuild its chunk exactly (the full chunk is stored instead). |
| `validate` | After each mod backup | Anything between the diff engine and the store: a row written under the wrong key, a wrong manifest reference, a chain that does not rebuild, a missing chunk or file. |
| `verify --deep` | On demand (store only) | Store corruption and broken chains, in any snapshot. |

Verify-on-write runs on the diff in memory, before anything is written. Validation reads the snapshot back from the store, so it checks the whole write path. The two overlap on purpose. Full validation adds little: carried-over versions were validated when first written, and `verify --deep` rechecks stored data. That is why it is off by default.

## Checking the store on its own: `verify --deep`

```bash
java -jar <dragonbackup jar> --store <store> verify <snapshot> --deep
java -jar <dragonbackup jar> --store <store> verify all --deep
```


`verify --deep` needs no source world. It rebuilds every chunk and file version a snapshot references (following diff chains) and compares each with the hash recorded when it was backed up; full chunk versions are checked by hashing their stored bytes. It detects corrupted store data, broken diff chains, and restore bugs. With `all`, each stored version is checked once even if many snapshots reference it.

Without `--deep`, `verify` only checks that every referenced version exists in the store.

Stores written before content hashes existed report those versions as "without hash" rather than failing.

## Checking a restored world by hand

`tools/compare_worlds.py` compares two directories at the same level the guarantee covers (chunk NBT, timestamp tables, file bytes):

```bash
python3 tools/compare_worlds.py <original world> <restored world>
```

## Why exact instead of semantic

Earlier versions compared worlds "semantically" by decoding both sides with the same canonicalization code and comparing the results. Because both sides went through the same code, any bug in that code was invisible to validation. Two real examples passed validation while producing broken worlds: restored 1.21.11 chunks with block arrays of the wrong length, and restored 1.14 chunks whose integer and float tags had changed type. Byte comparison does not depend on any of the code it is checking, and it is also faster.
