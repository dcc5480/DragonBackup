# Validation and verification

Restores are **byte-exact**: every chunk's data, every region file's timestamp table and every
other file comes back exactly as it was backed up. This page explains what that covers, how
each backup is checked as it is made, and the two ways to check backups afterwards. It is for
anyone who wants to know how far to trust a backup, and for developers changing the engine.

## What byte-exact means

| Data | What comes back |
|---|---|
| Chunks in region files (`.mca`, `.mcr`) | The uncompressed NBT bytes, identical: tag types, key order, list element types, float bit patterns and string bytes. Chunks stored whole come back with their original compressed bytes; chunks rebuilt from diffs are compressed again as Minecraft does it (see [compressed bytes](#compressed-bytes)). |
| Region timestamp tables | Identical, including the timestamps Minecraft leaves behind for deleted chunks. |
| Empty and short region files | A region file with only its header is made again. One too short to hold a chunk (under 8 KiB, for example left by a crash) is backed up as an ordinary file and comes back byte for byte. |
| Damaged region files | A region file with a chunk cut off (by a crash or an incomplete copy, say) is backed up as an ordinary file, with a warning (in chat too, once), and comes back byte for byte. Minecraft skips the chunks it cannot read either way. |
| NBT files (`level.dat`, `playerdata/*.dat`, ...) | The file's bytes, identical, including the compression container (Java's gzip with its original header, zlib, or none) and the root tag's name. |
| Jars | The file's bytes, identical, on any machine: entries are compressed again by the engine's own deflate, or kept compressed as they were if it cannot reproduce them. |
| Every other file | The file's bytes, identical. |

Region files are not identical as whole files: a restore writes chunks into fresh sectors, so
the sector layout and leftover bytes in unused sectors differ. Minecraft reads chunks only
through the location table, so this makes no difference to the world.

Files the backup leaves out (the four names in
[what is backed up](what-is-backed-up.md#what-is-left-out-by-default), and anything the rules
leave out) are not restored.

### Compressed bytes

A chunk stored as a diff is compressed again when it is restored. So is one kept as its stored
version whose `LastUpdate` or `InhabitedTime` was saved again. Its compressed bytes match the
original whenever the restore uses the same compressor as the game that wrote it:

- **zlib** (the default): Java's zlib at level 6. On sample worlds from Minecraft 1.2 to 1.21,
  including a Linux server world, all of about 22,000 chunks compressed again matched byte
  for byte. A game running on a differently built zlib (zlib-ng, for example) can write
  other, equally valid bytes. A restore on a Java whose zlib is built that way uses the
  engine's own port of standard zlib (`ExactDeflate`, about 1.2 times as slow) instead, so it
  gives the same bytes on any machine. Where that Java's own zlib wrote the chunks (its game
  did), the backup notices and records it with the diffs, and restores use that zlib for
  them, which gives their bytes back on that machine.
- **LZ4** (`region-file-compression=lz4`, Minecraft 1.20.5 and later): the engine reproduces
  both of lz4-java's compressors. Minecraft servers use its pure-Java one; a client may load
  its native library (the LZ4 C library). The two differ only in where a block's last match
  may start, which changed 2 of the 12 sample chunks. Each matched lz4-java 1.8.0 and 1.10.1
  (on arm64 and x86-64) on every sample chunk and about 750 generated inputs. A backup checks
  every changed LZ4 chunk (LZ4 compresses quickly) and records with its diff which compressor
  wrote it, so LZ4 chunks restore byte for byte from either.

The NBT is exact either way, and Minecraft reads either form. Which zlib wrote the chunks
depends on the server, not on each chunk. So a backup compresses again its first 64 changed
chunks and one in 64 after that (compressing a chunk takes about 1.4 times as long as diffing
it, measured on the test corpus). If one does not give its own bytes back, the chunks are
still stored as diffs, the backup's log gets one warning, and the snapshot's
`stats.diff_verify.compressed_differently` is `true`. Restoring then gives back the same chunk
data, compressed by Java's zlib, which the game reads as before.

A chunk saved with another compression type than its previous version (after a change of
`region-file-compression`) is a diff too: each diff records the compression type the restore
writes.

## How each backup is checked

1. **What changed.** A chunk is unchanged when its compressed bytes have the same 64-bit hash
   as the version the previous snapshot names. Only if the bytes differ is the chunk
   decompressed and compared by its uncompressed NBT, so a chunk compressed differently
   (another zlib build, or LZ4 from a client using the native library) is still unchanged.
   New chunks are stored without being decompressed at all. A file is unchanged when its bytes
   have the same hash. Anything else is stored as a new version.
2. **Each diff before it is stored.** Every diff is serialized, read back and applied to its
   base exactly as a restore will do it, and the result must equal the new bytes. If it does
   not, the whole version is stored instead. Each snapshot records the counts under
   `stats.diff_verify`:
   - `verified`: diffs that rebuilt the new version exactly;
   - `mismatch`: diffs that did not (the whole version was stored);
   - `unsupported`: chunks whose compression cannot be rebuilt (custom compression types),
     always stored whole;
   - `error`: diffs that raised an error (the whole version was stored);
   - `compressed_differently`: present, and `true`, only when a changed chunk did not
     compress again to its own bytes (see above).

   A `mismatch` count above zero is not data loss, but it points at a case the diff engine
   does not handle yet, and is worth reporting.
3. **Hashes.** Each stored version records one 64-bit hash, once per stored version rather
   than per snapshot (8 bytes per changed chunk or file):
   - chunks stored whole: the hash of their compressed bytes, as stored (`blob_hash` in
     `store.db`);
   - diffs: the hash of the uncompressed NBT they rebuild (`content_hash`);
   - files: the hash of their bytes (`content_hash`).

   A chunk wrongly taken as unchanged needs its new hash to equal the hash of that same
   chunk's previous version by chance: about one in 2^64 per comparison. A world of a million
   chunks backed up hourly for a century makes under 10^12 comparisons, so the chance of any
   false match over that time is below one in ten million. Longer hashes would add bytes to
   every stored version for no practical gain.
4. **Validation** of the whole snapshot against the world it was made from (below).

Restores check every chunk or file rebuilt from diffs against its recorded hash, and refuse to
write one that does not match. Diffs carry no checksum of their own, so this is what catches a
damaged diff during a restore. The error names the chunk and the stored versions it was
rebuilt from, so the damaged rows can be found:

```text
chunk region/r.0.0.mca:3,7 v12: rebuilt from full v4 + diffs v8, v12 does not match the hash recorded for v12
```

Restores and `verify` print the first 20 such problems. `restore` (as the mod runs it) also
lists them all, up to 10,000, in the store's log (`private/logs/`).

## Checking a snapshot against the world: `validate`

```bash
dragonbackup --store <store> validate <snapshot> <world> [--full-validate]
```

`validate` answers one question: does this snapshot reproduce this world? The mod runs it after
every backup (setting `validate`), against the temporary copy of the world it just backed up.

- **New versions** (everything the snapshot itself stored) are read back from the store and
  compared with the world: chunks stored whole byte for byte, diff chains by rebuilding the
  uncompressed NBT.
- **Versions taken over** from an earlier snapshot (unchanged since) are compared through
  their recorded hash: whole chunks by the hash of the world's compressed bytes, without
  decompressing them, and diffs by the hash of the world's uncompressed NBT. They were
  validated when they were stored.
- **Region files** whose size and hash equal the snapshot's, and that hold no new versions,
  are accepted without reading their chunks.
- **Files** are compared byte for byte.
- **Files not read again.** A backup does not read again the files and region files unchanged
  in size and modification time since the snapshot before
  ([files not read again](java-engine.md#files-not-read-again)), and its validation does not
  read them either: their entries are the earlier snapshot's, validated then. A change that
  keeps both size and time is backed up when the file's turn comes in the rolling read (within
  about 24 backups), with `--read-all` (setting `readAllFiles`), or after a validation fails.
- **Files read and found unchanged.** A file or region file the backup read whole, and whose
  hash is the one stored, was compared then and is not read a second time.
- `--full-validate` rebuilds the versions taken over too, and reads every file.

A snapshot that does not validate fails the backup. After a world backup the mod keeps the
temporary copy so that you can look at it, and says in chat where it is ([troubleshooting](troubleshooting.md)).

## Checking the store on its own: `verify --deep`

```bash
dragonbackup --store <store> verify <snapshot> --deep
dragonbackup --store <store> verify all --deep
```

`verify --deep` needs no world. It rebuilds every chunk and file version a snapshot names
(following diff chains) and compares each with the hash recorded when it was backed up;
chunks stored whole are checked by hashing their stored bytes. It finds damaged store data,
broken diff chains and restore bugs. With `all`, each stored version is checked once, however
many snapshots name it. Without `--deep`, `verify` only checks that every version a snapshot
names is in the store.

The mod runs the same check on a part of the store after each backup, so that damage is found
without anyone asking ([damaged backups](storage.md#damaged-backups)).

## How the checks relate

| Check | When | What it catches |
|---|---|---|
| Each diff before it is stored | Every diff | A diff that would not rebuild its chunk exactly (the whole chunk is stored instead) |
| `validate` | After each backup | Anything between the diff engine and the store: a row written under the wrong key, a wrong reference in the snapshot, a chain that does not rebuild, a missing chunk or file |
| The check of the store | After each backup, in the background, 1/24 of the store each time (`storeCheckEvery`) | Damaged store data and broken chains, in any snapshot; it is then [repaired](storage.md#damaged-backups) from a mirror or from the world |
| The check of each mirror | After each backup, in the background, 1/24 of the mirror each time (`mirrorCheckEvery`) | The same in the mirror, and anything the mirror is missing |
| `verify --deep` | When you run it | Damaged store data and broken chains, in any snapshot |

The diff check runs in memory, before anything is written, so it cannot notice a mistake made
while writing. Validation reads the finished snapshot back from the store and compares it with the
world, so it notices a mistake in any step of the backup: reading the world, making the diffs or
writing to the store. The two overlap on purpose. Full validation adds little: versions taken over were validated when first stored,
and the check of the store and `verify --deep` check stored data again. That is why it is off by default.

## Checking a restored world by hand

`tools/compare_worlds.py` (in the source repository) compares two world folders and lists every
difference. It compares what a restore promises to bring back exactly: the data of each chunk, the
timestamps in region files, and the bytes of every other file. It does not report differences that
[do not matter](#what-byte-exact-means), such as where in a region file a chunk is.

```bash
python3 tools/compare_worlds.py <original world> <restored world>
```

## Why compare bytes

Validation compares the stored bytes, not what they mean. An early version of Dragon Backup used
its own NBT reader to decode both the world and the backup, and compared the results. If that reader
had a bug, it misread both sides in the same way, and they still looked equal. Two
real bugs passed that way while producing broken worlds: restored 1.21.11 chunks with block
arrays of the wrong length, and restored 1.14 chunks whose integer and float tags had changed
type. Comparing bytes does not depend on any of the code it checks, and it is faster too.
