# Java engine

The backup engine exists in two implementations that share one store format:

- **Java** (`core/`): the engine the mods use. It is compiled for Java 8, so it runs with
  the game's own Java on every supported Minecraft version.
- **Python** (`src/mcbackup`): the original implementation. It stays as the reference
  engine and as test tooling.

Each can read, restore and verify stores written by the other.

## Command-line use

The CLI works on stores and worlds without running Minecraft:

```bash
(cd core && ./gradlew cliJar)            # builds core/build/libs/mcbackup-cli.jar
core/mcbackup --store ./store backup /path/to/world --no-environment
core/mcbackup --store ./store list
core/mcbackup --store ./store verify all --deep
core/mcbackup --store ./store validate 3 /path/to/world
core/mcbackup --store ./store restore 3 /path/to/output
core/mcbackup --store ./store restore-chunks 3 /path/to/world --from -4,-4 --to 3,3
```

The commands and options are those of the Python CLI (`python -m mcbackup`).

- **Global options**:
  - `--store`
  - `-q`
  - `--threads N`: worker threads; the default is the core count, up to 8. The mods pass
    their `backupThreads` setting here.
- **Commands for general use**: `backup`, `restore`, `restore-chunks`, `verify`, `validate`,
  `list`, `info`, `stats`.
- **Commands the mods call**: `mod-backup`, `mod-backup-environment`, `snapshot-counts`,
  `restore-files`, `restore-preserve-ignored`, `complete-restore-swap`, `prune`,
  `advance-tempcopy-queue`, `estimate-size`.

## How the mods run it

The CLI jar is embedded in each mod jar as `mcbackup/mcbackup-cli.jar`; the mod builds
produce it automatically.

1. On first use, `EmbeddedEngine` extracts the jar to `config/mcbackup/cli/`. The file
   name includes a checksum, so a mod update extracts the new engine next to the old one.
2. The mod runs it with the game's Java: `java -jar mcbackup-cli-<crc>.jar <command> ...`.

Running the engine in a separate process keeps its classes and its SQLite native library
out of the game, and a failing backup cannot affect the server. The mods' arguments,
progress files and notification files are unchanged from the Python engine.

`backupEngine` in `config/mcbackup/mcbackup.json` selects the engine:
- `"java"` (the default).
- `"python"`: uses the existing Python settings (`pythonExecutable`, `pythonPath`, ...).

## Compatibility with the Python engine

For the same input, both engines write:
- the same diffs, byte for byte (msgpack payloads);
- the same full versions;
- the same content hashes;
- manifests that reference the same versions.

`tools/java_parity.py` checks all of this. The Java engine differs in four ways:

- **Region-file hash.** The whole-file hash used to skip unchanged region files is XXH3
  (`_file_xxh3`) rather than BLAKE3 (`_file_hash`). Each engine ignores the other's key.
  The only effect is that the first backup after switching engines re-reads every region.
- **LZ4 chunk compression.** The Java engine reproduces lz4-java's pure-Java compressor,
  which Minecraft servers use, so LZ4 chunks rebuilt from diffs get their original
  compressed bytes back. The Python engine uses the LZ4 C library, which makes different
  choices for some chunks. See [validation.md](validation.md#compressed-bytes).
- **Unknown chunk compression.** Chunks with compression types outside 1–4, such as 1.15+
  external `.mcc` chunks, are stored as-is. The Python engine records the whole region as
  an error.
- **Payload JSON.** Manifest payload JSON is written compactly, which saves a little space.

Mixing engines on one store works, but there is no reason to do it.

## Speed

Measured on the LOTR series: 7 snapshots of a 5.5 GB modded 1.7.10 world with 1.18
million chunks, on a 12-core Apple M-series Mac. Every engine and thread count stores
exactly the same data.

| | Python | Java, 1 thread | 2 | 4 | 6 | 8 | 12 |
|---|---|---|---|---|---|---|---|
| First (full) backup | 60 s | 125 s | 68 s | 39 s | 29 s | 32 s | 23 s |
| 6 incremental backups (total) | 141 s | 65 s | 44 s | 37 s | 32 s | 30 s | 28 s |
| Slowest incremental | 44 s | 20 s | 13 s | 10 s | 8 s | 7 s | 7 s |
| `verify all --deep` | 172 s | 215 s | 128 s\* | 77 s\* | 57 s\* | 46 s | 50 s\* |
| Restore | 81 s | 57 s | 31 s | 16 s | 16 s | 13 s | 12 s |

\* Measured before a change that made deep verification about 10% faster. Times vary by
about ±3 s between runs.

- **Incremental backups** are 2.2× faster than Python even on one thread. Beyond about
  4 threads the fixed per-backup work dominates: reading and hashing every region file,
  and the single writer. That is why the mods default to half the CPU cores.
- **The first backup, and deep verification,** inflate every stored chunk. On this Mac,
  Python uses Apple's system zlib, which inflates about 4.5× faster than the zlib bundled
  with Java 17/21 (about 2,300 vs 500 MB/s). JDK 26 as built by Homebrew reaches
  1,400 MB/s. Java wins from two threads on. On Linux, Python and Java use the same
  plain zlib.
- **Validation** after a mod backup takes 2–4 s per incremental at 8 threads (4–14 s at
  one thread). The first snapshot takes 6 s (20 s at one thread).

The work is split by region file. Each worker reads the store through its own SQLite
connection, and a single writer thread records results in a fixed order. Snapshots
therefore come out identical whatever the thread count.

## Store page size

New stores (from either engine) use 64 KiB SQLite pages instead of SQLite's default
4 KiB. Most stored chunks are a few KiB, and with 4 KiB pages many of them straddle pages
and leave them part-empty.

| Page size | LOTR series store (4.15 GB of stored data) |
|---|---|
| 4 KiB | 5.12 GB |
| 16 KiB | 4.86 GB |
| 64 KiB | 4.36 GB |

Backup speed was the same with every page size, and restores were a little faster with
larger pages.

Stores made mostly of small diffs gain too. The 12 generated series (small worlds, 7
incremental snapshots each, mostly diffs) grew 16% less with 64 KiB pages: 3.08 MB
against 3.67 MB in total, smaller in 11 of 12 series. Chunk rows are appended to the table
in rowid order, so large pages pack them densely. Only the small primary-key index takes
scattered inserts. The cost is about 0.5 MB once per store.

A store's page size is fixed when it is created, so existing stores keep theirs.
Override the page size with `-Dmcbackup.pageSize=N`.

## Validation after mod backups

`mod-backup` validates each snapshot against its source (the temporary world copy).

**Quick mode (the default):**
- Every chunk and file version written by the snapshot is read back and compared with the
  source: stored chunks and files byte for byte, diff chains through their rebuilt
  uncompressed NBT.
- Content carried over from earlier snapshots is compared through its recorded 64-bit
  content hash. It was validated when it was first written, and `verify --deep`
  re-checks stored data.

**Full mode (`--full-validate`):** rebuilds everything, as the Python engine does.

[validation.md](validation.md#how-the-checks-relate) explains how this relates to
verify-on-write and `verify --deep`.

## Tests

- `cd core && ./gradlew test` runs the unit tests:
  - XXH32/XXH64/XXH3 against vectors generated with Python's xxhash;
  - ignore patterns against pathspec;
  - NBT round trips, msgpack encodings and real LZ4 chunks.
- `python3 tools/java_parity.py [versions...]` backs up every generated series with both
  engines, compares the stores row by row, and cross-restores. Presets for the large
  sample series: `--preset lotr-1710` and `--preset the-1710-pack`.
- `python3 tools/run_series.py --preset lotr-1710 --engine java` times a large series.
- The end-to-end tests (`tests/server`, `tests/singleplayer`) use the Java engine by
  default. Set `MCBACKUP_TEST_ENGINE=python` to run them with the Python engine.
