# Testing

Testing runs in layers, from fast checks that CI runs to real Minecraft servers. Automated layers should catch data-integrity problems before anything is tested by hand in game.

**Sample data.** The repository holds everything the CI tests need: the chunk corpus in `tests/fixtures` and the generator that builds test worlds on a vanilla server ([below](#generated-sample-series)). Some tools also take larger sample worlds by preset name (`--preset lotr-1710`, for example): those are the maintainer's own worlds, kept in a gitignored `Sample Worlds/` folder and not published, so on another machine those steps are skipped and say so. `tmp/` is a gitignored scratch folder the tools make as needed for their outputs and logs.

## 1. Engine tests (CI, about 5 minutes)

```bash
(cd core && ./gradlew test cliJar)            # the engine's unit tests, and the command-line tool
python -m pip install -r requirements-dev.txt
python -m pytest                              # tests/ci: the command-line tool on real worlds
```

CI runs both on Linux and Windows (`engine-tests` job in `.github/workflows/build.yml`), and on macOS when started by hand (see [CI](#ci)). The Python tests run the command-line tool (`tools/java_cli.py`); they build their worlds from `tests/fixtures/corpus` with a small library for world files (`tools/mcdata`: NBT, region files, chunk compression, block palettes) and read manifests with `tools/storeinfo.py`.

The unit tests (`core/src/test`) cover, besides hashes, ignore patterns and the formats' building blocks:

- **Diff engine** (`DiffTest`): every chunk pair and LZ4 chunk pair in the fixtures diffs and rebuilds exactly (compressed bytes too), diffs between unrelated chunks of each version verify (worst case), every corpus chunk canonicalizes and re-encodes exactly, NBT round trips of every corpus chunk and file, real `level.dat` versions, and targeted cases (type changes, key reordering, `-0.0`, empty keys, raw strings, NBT file containers and gzip from other programs, entities aligned by UUID, block entities by position); palette packing matches a reference implementation for every bit width, and follows `DataVersion` (continuous before 1.16, padded from 1.16).
- **Stored layouts** (`StoreFormatsTest`): diff paths and the compact layout round trip, the dictionary (and that a diff in an older layout is refused), payload deltas (and deltas between region entries held compactly and as plain maps, in every mix, agreeing), re-saved chunks' fields in both chunk layouts and their rows, which formats count as already compressed, when full versions are deflated, the default restore rules, and which manifest entries a restore writes nothing for (so a Windows name check skips them).
- **Manifests in memory** (`ChunkMapTest`): a region entry held compactly (a short and a long a chunk) holds every value a backup writes and keeps any other as it is (odd keys, negative or non-integer numbers, references with leading zeros), equals and hashes as the plain map, survives puts, removals and iterator changes, orders chunks the same whatever order they came in, and writes the same JSON; payloads stream through the reader, also handed over one byte at a time, with entries read compactly, and the stream parser reads every JSON value the text parser did and refuses the same malformed ones; length counting matches the written length.
- **Moving and copying folders** (`FileOpsTest`, `TreeCopyTest`): a folder moved to another drive (by the engine and by the mods' own restore swap) is copied whole beside the target, renamed into place, and only then deleted, and a failed copy leaves the original and no partial target (with `DRAGONBACKUP_OTHER_DRIVE` set to a folder on another drive, a real move there and back); the Windows world copy takes everything, hidden files, empty folders and modification times included, except the `session.lock` a running game holds locked, and stops when cancelled; with the engine's rules (`ScanPolicy.worldCopyFilter`, which the mods load in their own process) a world's copy leaves out what its backup does (a cache, a `DO_NOT_SEND` folder, a rule file's folder) and keeps what it backs up privately, and the cp plan copies folders whole except those with something left out.
- **Moving the backups** (`StoreMoveTest`): when `backupStore` changes, the store is renamed on the same drive and the deletion queue's paths follow it; on another drive (`DRAGONBACKUP_OTHER_DRIVE`) it is copied and the old folder queued as `moved-store`; a folder that holds files is never merged into, nor one inside the other; a shared absolute path gives each game folder its own folder (the next name when another existing game folder owns it, the same one when its owner is gone), named after a MultiMC or Prism instance rather than `.minecraft`; a folder outside the game folder that is missing is not created again (a drive unplugged, or a mount point without its drive), backups and the commands that read backups refuse with a reason (and progress files do not make the folder again), and a move away from a missing folder, or to a folder whose `backupStore` path does not exist, waits instead of starting over; chat paths are shown relative to the game folder or by their setting. At startup, the mods wait while a restore helper holds its lock, and not when none was started or it is long gone.

`tests/ci/` covers:

- **Test library** (`test_nbt.py`, `test_lz4.py`): `tools/mcdata` parses and writes every corpus chunk and NBT file byte-identically (tests change chunks with it), and its LZ4Block round-trips and reproduces both of lz4-java's compressors (Java and native library) on the fixture chunks; LZ4 worlds back up and restore byte for byte, also when written by lz4-java's native library (their diffs record that compressor). The engine's `Lz4Block` is checked against what lz4-java 1.8.0 and 1.10.1 wrote with each compressor for 312 inputs (`CoreFormatsTest`).
- **End to end** (`test_end_to_end.py`): builds two world versions from the corpus, backs both up through the CLI, restores each snapshot and requires a byte-exact match, validates, and checks that `verify --deep` catches a corrupted store. A second test backs up all 8 snapshots of each series fixture and requires multi-layer diff chains to exist and restore exactly. Another checks that a snapshot identical to the previous one shares its payload file. Another covers region files that are too short or have a chunk cut off: they must come back byte for byte, also when they turn into readable region files or back. Another stores a file over 64 MiB in an environment (with a 96 MB heap, so it must never hold the file whole) and checks that a changed byte stores one new part and an unchanged file none, that it restores byte for byte and `verify --deep` finds a damaged part, and that the large file and a world left in the environment get warnings.
- **Import** (`test_import_command.py`): `import` takes a server folder, a zip written with Windows separators and a tar.gz served over HTTP, with `--restore-check`. The sources must be untouched, the temporary copies gone, the ignored `backup/` folder reported, and every snapshot must restore exactly. It also checks that a rerun imports only new sources, that a snapshot whose source no longer matches stops the import, that a source holding two worlds needs `--world`, that sources named alike are ordered by save time with ties broken by chunk save times (warning only when the given order decided) and identical copies reported as unchanged, that `--environments` pairs server folders with worlds by position (gaps, leftovers and `--environment` standalone ones included), without the worlds, as linked and checked environment snapshots that a rerun finds again, that an environment can come from the world's own archive and from an environment sources file with gaps, and that zip links (one in ZIP64 form) are ordered by save time through byte ranges, with a clear error when the server sends none, and that zips that are cut off (with `--no-partial`) or empty are named with the reason before anything is imported (or skipped and reported with `--skip-unreadable`, which keeps the readable half of a world and environment pair) and a world folder given as its own environment is refused, that a large environment file is stored in parts and restore-checked, and that sources sharing a name are named after the folders where their paths differ (also unit-tested in `ImportLabelsTest`).
- **Chunk hashes** (`test_chunk_hashes.py`): full chunk versions carry the hash of their compressed bytes and diffs the hash of their NBT; chunks recompressed with the same NBT count as unchanged; undecompressable chunks are kept; `verify --deep` catches a changed byte; a store from a newer format is refused.
- **Diff dictionary** (`test_diff_dictionaries.py`): every new diff uses the built-in dictionary and names its base by version; the shipped dictionary files are unchanged (pinned hashes) and the jar carries them; a restore refuses a diff that no longer matches its hash and names the chunk and versions.
- **Chunk range backups** (`test_chunk_range_backup.py`): a backup of a range spanning two region files, from a source holding only those chunks, lists the range's chunks (one of them removed) with the rest of snapshot 0, is made by `mod-backup` from a copy of only those chunks and validated against it, restores whole as snapshot 0 with the range's chunks (and `validate` checks that whole world), puts its chunks back with `restore-chunks` (warning about chunks beyond it), and the next full backup restores exactly; two overlapping range backups of different world versions, made with `backup --from` from the whole world, on top of a full backup, restore whole (each validated) with each chunk from the latest snapshot whose range holds it, and out-of-range chunks keep the full backup's re-saved values; `complete-restore-swap` applies a `prepared_chunks` restore to a closed world, keeping everything outside the range and the original region files (also when it is cut short and runs again); notes are set, replaced (also with values starting with `-`) and removed with `note`, and `list --json` shows them with the initiator.
- **What a restore keeps** (`test_restore_preserve.py`): after an environment restore Dragon Backup's settings (`config/dragonbackup/`, `plugins/DragonBackup/`, `dragonbackup-ops.json`) are the current ones, restored ones the folder no longer had are removed, the store is carried over, `cache/` is dropped and other backed-up files come from the snapshot; after a world restore the world's `dragonbackup-ops.json` and a path named in the world's own restore rules are as they were (absent stays absent). `complete-restore-swap` of an environment snapshot that holds old copies of the worlds (a custom level name, a plugin world, `saves/`) keeps every current world whole; restoring a world with the environment gives the restored world without files written since. A folder a user's rule leaves out of backups (`bluemap/`), other mods' `backups/` and `saves/` (even while a rule lets it into environment backups) replace an older snapshot's copies whole, with nothing merged. The swap uses the environment rule files the mod names in the state (in `config/dragonbackup/` or `plugins/DragonBackup/`), not the world rules, and ignores a kept path with `..`. A world and an environment restore with `--swap-into` leave out what persists (a kept file, a kept folder with a dropped one inside, which is still written, and for the environment an excluded path) and end up, after the swap's preservation, exactly as a restore that wrote everything.
- **Restore paths** (`test_restore_safety.py`): a snapshot naming `../`, `sub/../../`, an absolute path or a drive is refused by `restore` before anything is written. NBT nested deeper than Minecraft allows (512 levels) is refused as malformed (`CoreFormatsTest`).
- **Symbolic links** (`test_symlinks.py`): links to files and folders, inside the world and outside it (absolute and `../`), are backed up as links, not followed, named in a warning and kept only in the private data; `validate` passes, and fails once a link changes; a restore of a snapshot with links pointing outside is refused before writing anything and names them; `--outside-links ignore` restores the links inside the folder and names the others; a crafted store (a target that climbs out, `..` after a name, an absolute target, a link inside another link, a link path outside) is refused, and with `ignore` makes no link that leads outside; a store copied without `private/` restores without links; `--outside-links on` makes the outside ones too, still never at a place outside the folder or under another link; another mode is a usage error; `mod-backup` names links for the mods' chat (`Warning: world:`) only when they first appear or change; links a `>` rule names are backed up through (a folder and a file outside the world) and restored as a folder and a file, while a loop stays a link (also `FileOpsTest`, the engine's filtered copy, and `TreeCopyTest`, the mods' world copy). A folder that cannot be read is named in a warning.
- **Deep NBT** (`test_deep_nbt.py`): a chunk and a file nested 600 levels deep (deeper than the engine and Minecraft read) are stored whole and restore byte for byte.
- **Deletion queue** (`OrphansTest`): only what Dragon Backup makes is deleted, by name (temp copies, restore leftovers, `.tmp` files in `snapshots/`), a moved store's old folder only while it holds only stores; a list naming another folder, a drive's root, the home folder or a folder holding the current one deletes nothing and drops the entry.
- **Re-saved chunks** (`test_resaved_chunks.py`): chunks saved again with only `LastUpdate`/`InhabitedTime` changed keep their stored version and get one row per region and snapshot (top-level and `Level` chunk layouts, on top of full versions and of diffs, values carried over unchanged snapshots); every snapshot validates and restores exactly; a damaged or missing row fails `verify` and the restore; `restore-chunks` writes a re-saved chunk's values. `test_chunk_restore.py` checks that oversized chunks (`.mcc` files) are stored as chunks and diffed, not as file copies. Chunks compressed by another zlib than Java's are still diffed and restore with the same data (the backup warns once in its log), and chunks saved with another compression type (LZ4 and back) are diffs whose rows record the type, restoring with the compression they had.
- **Names across systems** (`test_backslash_names.py`): a backslash in a name is kept, stores carried from Linux or macOS keep working on Windows, names Windows cannot hold are refused by name there, zips use `\` as a separator only when no name has `/`.
- **File storage** (`test_file_storage.py`): store format 8. Logs stored as append diffs, configs compressed, copies shared (by hash for the same path, by bytes for another); a renamed log stored as an append diff of the file it was, and a copy of an append diff as an empty one; a hash match with different bytes is not used; damaged compressed data fails `verify --deep`. A log over 64 MiB (with a 96 MB heap) is stored in compressed parts, then as append diffs while it grows by at most a part, and in parts when it grows more or changes in the middle; every snapshot restores exactly and a damaged append diff fails `verify --deep` and the restore; an unchanged empty file keeps its version. Each snapshot is restored, validated and verified.
- **What backups leave out** (`test_ignore_rules.py`): environment rule files (with negation), a world's own rules and the defaults (other mods' backups; folders named cache backed up, except a launcher's `/cache/` and CoreTweaks', VoxelMap's privately), a negated rule overriding a default, a store inside the folder, saved logins, `estimate-size`, and what `restore-preserve-ignored` carries over (and drops, also inside a folder it keeps).
- **Private part** (`test_private_store.py`): store format 10. The game folder's logs and crash reports go to `private/store` by default (nothing of them outside `private/`; `find` marks them private), under the snapshot numbers, as append diffs of their own; every snapshot restores exactly and verifies; a copy without `private/` restores the rest with a warning and `verify` notes it; `?p`, `p`, `!p` leaves `p` private, `!?` takes a file back, `?!` is no rule; deleting a snapshot deletes its private part; `rewrite --random` gives a name the same replacement in both parts, and `remove` reaches the private part. By default a world's player files, advancements, statistics and logs, and a game folder's JVM crash logs and other logs anywhere, list of players, server list and screenshots are private, and both restore exactly, or without those from a copy without `private/`. A `?` rule takes back a file inside a folder an earlier rule leaves out, while a folder whose name says not to send it is still not looked inside. A chunk range backup of a private dimension takes one in the private part too, one elsewhere names the previous private part (which `delete` then keeps), and both restore whole as expected; `restore-chunks` restores the private dimension, and refuses it when the store was copied without `private/`. Imports (with `--private` and `--restore-check`) and a mod backup of two world folders, each with its own rules, split the same way, and the latter records each folder's rules under its name, which `apply-private-rules` follows. Both parts carry the store's identity: a store made again beside an old private part, and a store with another's private part, are refused (backup, restore, verify, find) without touching the old part, and a private part without one takes its store's. `CoreFormatsTest.privateRules` checks the rule syntax (`\?`, a bare `?`, restore rules without `?` rules), and `repeatedDefaultsKeepScansPruning` that the defaults listed again (as the mods' rule files do) decide the same and still let scans skip left-out folders.
- **Progress** (`test_progress.py`): the progress file the mods read. A mod backup and its check, and a restore, end with each phase's files and work (lengths plus 64 KiB a file) done equal to their totals, private files included; `snapshot-counts --json` gives a restore's work; a restore keeps totals the mod wrote first; no progress line when the output is not a terminal. `ProgressEstimateTest` checks the mods' time-left estimate (a steady rate, no estimate before it settles, a stall that never moves the share back, later phases from this world's earlier rates or the machine's own speed, the world copy, the wording) and `DragonBackupPermissionsTest` the levels of `schedule`, `quiet` and `progress` and each player's own progress bar choice. `DragonBackupCommandsTest` checks that every page of `help` fits the closed chat (10 rows, lines wrapped at the default width) and the pages together are the whole help, that every command has its own help (`help <command>` and `<command> help` alike, readable at level 0, and `start help` starts nothing), `cancel` with nothing to cancel and with a `start all` waiting, the "no backups yet" replies of `list`, `info`, `restore`, `note` and `restore chunks`, the whole chunks a range covers (corners in either order), and marking corners (a second mark in another dimension is refused; `cancel` drops the marks).
- **Private data** (`test_private_data.py`): store format 9. Manifests and shared logs hold no absolute path and no initiator (they are in `private/`, and `list --json` still shows them to the owner); a store copied without `private/` restores with its linked environment, a moved one follows its relative links and records the new path; validation leaves out what a snapshot's edits list.
- **Store editing** (`test_store_editing.py`): `find` reports every stored version holding a player's UUID, as an int array in a chunk (also in a diff version that inherits it) and a player file, as most/least longs in `level.dat`, as text in a log and in a file name, with the snapshots using each version, but not another player's; with or without dashes, any case; a text search is case-sensitive unless `--ignore-case`. `remove` takes a player's file and the logs out of every snapshot and leaves neither name nor content in the database, its write-ahead log or the payloads (`find` finds nothing); removing from some snapshots keeps the versions the others name; a version built on a removed one is stored whole first: a log's append diff, a copy with the same content, a renamed log that grew, a chunk diff, and a file over 64 MiB stored in parts; removing whole region files deletes their rows and region entries; every snapshot verifies and restores exactly afterwards; a dry run changes nothing; `remove` refuses to start while the write lock is held. `rewrite` replaces a player's UUID in a chunk's diff chain, `level.dat`, a player file (renamed), a log and a gzip log, so `find` finds only the new one, every snapshot verifies and restores as the world written with the new UUID would, records what changed, and still validates against its own world, and the next backup of that world stores it as it is; a text is replaced with the logs' append diffs kept; a file over 64 MiB is rewritten as it streams (the UUID across a read boundary); a renamed file keeps a copy with the same content working; a dry run changes nothing. Removing a log from one snapshot, or a region file from one snapshot, leaves the deleted version as a placeholder and computes the version built on it again (nothing stored whole); `delete` removes snapshots (their private files too), every remaining one verifies and restores exactly, the latest snapshot's number is not used again, and an environment snapshot a world snapshot links to is kept unless that one goes first; compacting is skipped with a warning without room on the disk, and otherwise leaves no free pages in a store without auto-vacuum; `rewrite` stays within a 64 MB heap on twelve versions of a 6 MB log (it ran out of memory before) and deletes the parts a large file no longer uses; `find` and `rewrite` take regular expressions (with groups), any case, and random replacements that stay one per match and keep its shape, and look inside zip files (entry names and contents, stored entries kept stored). A zipped world over 64 MiB is searched and rewritten as it streams: entry names, a region file's chunks, `level.dat`, and an entry too large to hold; a placeholder is an empty diff of its nearest kept ancestor in the diff tree, and deleted versions nothing is built on keep their places, so later backups' versions get the bases they would have had (checked by decoding the bases with the engine); deleting the snapshot where chains start leaves each chain's full version in place holding the next version (every row keeps its place and base, the dry run counts the same, the next backup's version goes where it would have); deleting a middle snapshot changes only versions saved from it on (the unchanged chunk and file keep their rows), stores nothing whole and makes the store smaller.
- **Moving between the parts** (`test_move_parts.py`): `move-private` moves logs, a player file and a nether region file out of every snapshot into the private part, which makes a private snapshot for each snapshot that had none; their versions move as they were (a chunk is still a diff of its earlier version), nothing of them stays in the store itself, every snapshot verifies and restores exactly, and each records the move; `move-main` moves them back the same way. A log whose history alternates between the parts (rules changed) ends up in one part, removal markers included, restoring as before both ways. A chunk range snapshot sharing the previous private part goes on sharing it when it lists the same versions of what moved (its base's untouched region file and files), and gets its own, a copy of that one, for a region file the range changed; a later range backup of a moved region file takes one in the private part. A copied file and a renamed log are stored built on paths that stay: `move-private` of one without the other is refused before anything changes, listing them (also in a dry run), and with `--leave-copies` the moved one is stored whole, or the one that stays by `remove`'s rules; a small copy with the same content, stored on its own, counts too, empty files do not; `move-main` leaving a copy in the private part moves anyway and warns, listing it. A leading `?` or `>` in a command's patterns (`--path`, `--exclude`, `--include`, `--private` and the environment ones) is refused, and `\?` stands for the character itself in `remove` and `backup` alike. `apply-private-rules` with the last backup's recorded rules (kept privately) moves the logs and player file earlier backups kept in the store itself, a rule file and `--private` come after them, a rule file keeping them public moves them back, and a backup that recorded no rules is refused. A move stopped with the path in both parts finishes when run again (nothing copied twice); a large file moves with its parts; a store whose snapshots name a private part copied without `private/` is refused; a dry run changes nothing.
- **Modification times, attributes, empty folders and files not read again** (`test_file_times.py`, `FileAttrsTest`): every file's and region file's modification time (a region file without chunks, a zero-byte one, a file stored in parts) is recorded to the millisecond (to the second on Java 8 on macOS) and set again by `restore` and `restore-files`; a backup where only a time changed records it, and each snapshot restores its own; on macOS a Finder alias keeps its type, creator and alias flag and nothing else of its Finder info and goes to the private part with bookmark-like data, a document with a colour label keeps no attribute, and a restore sets no attribute outside the list; empty folders (also one holding only what the rules leave out, and a private one in the private part) are made again by a restore; files unchanged in size and time are not read again, while a large file changed where its sample reads and a region file whose header changed are, files modified just before a backup are read by the next, `--read-all` reads everything, `mod-backup`'s validation does not read what its backup did not (a change keeping size and time waits for a backup that reads everything), and after a failed validation the next backup reads everything.
- **Partial imports** (`test_partial_imports.py`): a zip cut off in a region file is imported as a partial snapshot, named "Partial: cut-off zip" with the source's label and the cut in its note and what the zip held in `private/logs/partial-snapshot-<n>.json`, shown as partial by `list --json` (the mods refuse it in game from that); a zip cut before its `level.dat` is skipped with a warning (both orderings), unless its `level.dat_old` is there, which marks the world as well; the snapshot (ordered by save time, read member by member, with `--restore-check`): its name and metadata say so, the files after the cut and the region file's chunks after it are listed as in the snapshot before while its whole chunks are kept, `restore` and `restore-chunks` refuse it without `--allow-partial`, a restore with it gives the zip's chunks and the earlier ones, `restore-files` works, the store's log lists what the zip held, and the whole world imported next is stored as after the snapshot before the partial one; a zip cut in another file lists it as before and keeps what was read of it in `.dragonbackup-partial/`, which only a pattern naming that folder restores; a region file cut in its header is listed as before; `--no-partial` refuses a cut-off zip as before (also in `test_import_command.py`).
- **Cut-off backups** (`test_cut_off_backups.py`): a backup cut off before its snapshot was written (its manifest gone, some of its rows not reached, its record that it was writing kept) is deleted by the next backup, which then restores exactly, or with `--keep-cut-off` kept as a partial snapshot ("Partial: cut-off backup"): the rows it wrote in place of the snapshot before's, what it did not reach as before, restores refusing it without `--allow-partial`, and the backup after it restoring exactly; `verify --deep` passes.
- **Region files Minecraft moved** (`test_region_moves.py`, `RegionMovesTest`): a world whose `region/`, `entities/`, `poi/`, `DIM-1/` and `DIM1/` region files move to 26.1's `dimensions/minecraft/<dimension>/` between two backups, then changes and stays unchanged, stores the same chunks and rows as one that did not move (each moved entry naming its old path in `_rows`, the old paths' chunks marked removed), restores, validates and verifies exactly, and `find` lists both paths' snapshots; deleting the snapshot before the move, removing the old paths (then the new ones, which erases their versions), removing only the new paths (the old snapshots keep theirs) and moving a moved dimension to the private part all leave every snapshot restoring exactly (with the old naming by path, the removal loses versions: checked); an old path written again beside its moved copy is stored apart (`<path>#<snapshot>`). The path mapping (any folder prefix, 1.16's mod dimensions, paths that never moved) is a unit test.
- **Other commands the mods run** (`test_mod_commands.py`): `restore-files` with names and patterns, file permissions kept by restores, the world swap after a restore (one folder, and Bukkit's several), a swap cut short at each of its steps undone while it moved folders and finished from there while it carried over (two folders, also journaled folder by folder before 2026-11; a game folder, keeping what it already moved), one whose restored copy is gone putting everything back, a world folder that is a link swapped where it leads, temporary copies queued and deleted (`advance-tempcopy-queue`) or pruned, and the world a restore replaced kept until the second backup start after it (or `prune orphaned all`).
- **Command-line help** (`test_cli_help.py`): every command has a help page (`help COMMAND`, `--help`, `-h`), usage errors exit with 2, commands that read a store create none and change nothing in one from an older format (no upgrade, no log) or on read-only media, and `restore` takes `latest`.
- **Older stores** (`test_store_upgrades.py`): stores written by the engines of formats 9 to 12 (`tests/fixtures/stores/`, made by `tools/make_store_fixture.py`) verify and restore every snapshot exactly, and still do after a backup upgrades them; a store created before format 9 is refused by every command and left unchanged.
- **CI areas** (`test_ci_areas.py`): which CI jobs a set of changed files runs (`tools/ci_areas.py`).
- **File retries** (`test_file_retries.py`, and `FileOpsTest` in `core/`): deletes survive files appearing mid-delete (Finder's `.DS_Store`), and renames wait for a file another program holds open (Windows).

### The fixture corpus

`tests/fixtures/corpus/<version>/` holds about 5 MB of real chunks, chunk pairs, NBT files and *series* (the same chunk across all 8 snapshots of a generated series, so the end-to-end test exercises multi-layer diff chains). It is extracted from the throwaway `Sample Worlds/Tests/*` worlds and the generated series by:

```bash
python3 tools/build_test_corpus.py
```

Add a version by adding its sample world(s) to `SOURCES` in that script. Only use throwaway worlds made for this project (generated by the harness, or played by the project's authors): the corpus is committed to git and published with it.

### Generated sample series

```bash
python3 tools/harness/generate_series.py 1.21.11 1.14.1 --snapshots 8
python3 tools/harness/generate_series.py 1.21.11 --snapshots 32 --name long
python3 tools/harness/generate_series.py 1.21.11 --snapshots 4 --name lz4 --property region-file-compression=lz4
```

The generator plays a vanilla server of the given version with deterministic scripted edits (building and digging with varied blocks, chests with items, mobs spawned and removed, new areas loaded, time passing) and copies the world after each step to `Sample Worlds/Generated/<version>/<name>/gen-<i>`. Series exist for 1.5.2, 1.6.4, 1.7.10, 1.12.2, 1.14.1, 1.16.5, 1.17.1, 1.18.2, 1.20.1, 1.21.11 and 26.3. Before 1.7 there are no block-editing commands, so those series rely on the world changing by itself (time, weather, mobs, growth).

Use at least 4 snapshots: in the jump layout a chunk's diff n is based on diff n − lowbit(n), so the first diff-on-a-diff is its 3rd diff (4th stored version), and three layers need 8.

## CI

`.github/workflows/build.yml` runs the engine tests (Linux, Windows) and every jar's build. GitHub bills this repository's runs by the minute (macOS
at ten times Linux, Windows at twice), so a run does only what a push needs:

- A push that changes only Markdown, `docs/`, `LICENSE` or `.gitignore` starts no run.
- The `changes` job (`tools/ci_areas.py`) compares the push with the last successful
  run's commit and starts only the job groups whose files changed: the engine (`core/`,
  `tests/`, `tools/`), Bukkit, Fabric, NeoForge or Forge (each loader's projects;
  `core/`, `mod-common/`, `mojang-compat/` and `test-mods/` start all four). A change to
  the workflow, or a path no rule knows, starts everything. Since the comparison is with
  the last successful run, a failed or cancelled run's changes are tested again.
- A newer push to the same branch cancels the run in progress.
- macOS runs only in a run started by hand, which runs every job:
  `gh workflow run build.yml`. The full suite runs locally on macOS before a push.

Push several commits at once rather than one at a time, and run the local suite first.
`python3 tools/ci_areas.py FILE...` shows which jobs a set of files would start.

## 2. Headless server tests (on demand)

```bash
DRAGONBACKUP_SERVER_TESTS=1 python -m pytest tests/server -v
```

`tools/harness/` downloads and caches (in `~/.cache/dragonbackup-harness`, or `$DRAGONBACKUP_HARNESS_CACHE`) everything a server needs: the vanilla server jar from Mojang's version manifest, the Fabric server launcher, Fabric API from Modrinth (the bundled jar players install), and the exact JDK version Minecraft declares (a local one if available, otherwise from Adoptium). It builds the mod for the target version, starts a real dedicated server with RCON, and asserts on the world files directly (`harness/world.py`).

`tests/server/test_fabric_server.py` makes changes without saving, runs `/dragonbackup start`, changes the world again, stops the server, restores the snapshot, and checks that the restored world has exactly the pre-backup state (block, entity rotation and its tag type, time of day), on every Fabric target in the CI matrix and on each target's `tested_versions` (the far end of the Minecraft range its jar declares, with the newest Fabric API for that version). This checks that the mod really flushed the world before copying it, which is the class of bug behind stale 1.14.1 restores.

Versions come from the Fabric CI matrix (`tools/harness/server.py`, `fabric_runtime_versions`). To try a jar on versions it does not claim yet, build it to accept any version and name the extra versions: `DRAGONBACKUP_FABRIC_RANGE='*' DRAGONBACKUP_FABRIC_EXTRA="1.21=1.21.1 1.21.5=1.21.1"` (version=target). `tests/singleplayer/test_fabric_singleplayer.py` uses the same list.

`tests/server/test_forge_server.py` runs the same scenario on Forge 1.7.10, 1.8.9, 1.10.2 and 1.12.2 servers (installed with the official Forge installer, cached per version), including the in-game restore, a restart on the restored world, and an environment backup and restore. These versions have no `/forceload`, so the marker block sits in the spawn chunks. Blocks in pre-1.13 worlds are checked by numeric id.

`tests/server/test_forge_legacy_server.py` runs Forge 1.6.4 and 1.5.2 servers with a custom `level-name`. These versions have no `/setblock`, so the unsaved change is the world time, which reaches `level.dat` only if the mod flushes the world. For 1.5.2 the harness puts FML's libraries in `lib/` itself (FML would try to download them from a site that no longer exists), including `deobfuscation_data_1.5.2.zip` from the Internet Archive, checked against the SHA-1 in Forge's own jar. `tests/singleplayer/test_forge_legacy_singleplayer.py` drives 1.6.4 and 1.5.2 clients (`test-mods/autopilot-forge-legacy`, built by `forge-legacy`'s `autopilotJar` task) through a backup and an in-game restore that leaves to the title screen and reopens the world. portablemc's copy of these client jars carries no Mojang signature, so the harness passes FML's `-Dfml.ignoreInvalidMinecraftCertificates=true`; on macOS it supplies LWJGL 2.9.0's own native library. The 1.5.2 client gets FML's deobfuscation data in `lib/` too, and runs in a home folder of its own (`user.home`, or `APPDATA` on Windows) whose default game folder is the test's: FML 1.5.2 sets up its folder where the game keeps it by default before the launcher's game folder applies, and would otherwise use the user's own.

`tests/server/test_watchdog.py` checks that the save before a backup is not taken for a hung server, where the server thread waits for its chunk writes: on Fabric 1.15.2 and 1.17.0 and Forge 1.15.2 vanilla's watchdog allows 3 s (`max-tick-time`), on Spigot 1.16.5 its own allows 10 s, and the save is made 12 s (Spigot 25 s) longer with `-Ddragonbackup.testSaveDelayMs`; the server must live through it and the backup succeed.

`tests/server/test_bukkit_server.py` runs the Bukkit plugin on Paper (downloaded from PaperMC's API, SHA-256 checked) with `level-name=survival`. On 1.21.1 it changes blocks in the overworld and the nether (separate folders on Bukkit), backs up, checks that the snapshot holds all three world folders and that neither they nor an unloaded world folder leaked into the environment snapshot, then restores in game: the server stops and the helper swaps every folder back after the process exits, and the server starts again on the restored worlds. On 1.8.8 and 1.12.2 it backs up and checks the snapshot's folders. On 26.3 (one save folder holding every dimension) it runs the same flow as on 1.21.1, and on Purpur 1.21.11 (downloaded from Purpur's API, MD5 checked: the only checksum it publishes) and Spigot 1.21.1 (built locally with SpigotMC's BuildTools, since Spigot publishes no server jars; cached per version). `test_environment_restore` restores an environment snapshot in game on Paper 1.21.1 and 26.3, Purpur 26.3 and Spigot 1.21.1 and checks that plugins and configs went back while every world folder (including `survival_nether` and `survival_the_end` and a world the server never loaded) and a folder the plugin's environment rules leave out kept their newer contents.

`tests/server/test_forge_family_server.py` runs the NeoForge mod on NeoForge servers and the Forge 1.20.1 mod on Forge servers (both installed with the official installers, SHA-1 checked), for every version in the CI matrix and at both ends of each jar's range (NeoForge 1.20.3, 1.20.4, 1.20.5, 1.20.6, 1.21.1, 1.21.5, 1.21.6, 1.21.10, 1.21.11, 26.1, 26.1.2, 26.2 and 26.3; Forge 1.14.4, 1.15.2, 1.16.1, 1.16.5, 1.17.1, 1.18, 1.18.2, 1.19, 1.19.2, 1.19.4, 1.20, 1.20.1, 1.20.2, 1.20.3, 1.20.4, 1.20.6, 1.21.1, 1.21.5, 1.21.6, 1.21.10, 1.21.11, 26.1, 26.1.2, 26.2 and 26.3): backup of unsaved changes, in-game world restore (the swap runs when the loader reports the server stopped), a restart on the restored world, and an environment backup and restore. The backup test also plants old status files and checks that only the newest 20 successful ones are kept while a failure's file stays. `tests/singleplayer/test_forge_family_singleplayer.py` does the singleplayer flow on the same NeoForge and Forge versions (on macOS, 1.14-1.17 clients load the official GLFW 3.3.8 instead of the one in their LWJGL 3.2, whose display-name lookup fails on recent macOS, an error Forge's early loading window, 1.16.1 and 1.17.x turn into a crash; the Forge autopilot is built for the version it runs on, since sending commands changed within the 1.19 range) with their autopilots (`test-mods/autopilot-neoforge`, `test-mods/autopilot-forge-modern`, built by `forge-1165`, `forge-1202` and `forge-12111` for their versions); both loaders write the game log only to `logs/latest.log`, which the harness follows. Clients start through `tools/harness/portablemc_run.py`, which supplies the `{ROOT}` installer variable NeoForge 26.x needs and portablemc lacks, passes Forge 49.0.x (1.20.3) the library folder (`-DlibraryDirectory`; it would look for its patched game jar under the game folder, as Mojang's launcher lays it out, and exit silently), and puts the game jar after Forge 1.5.2's on the class path (portablemc puts it first for old versions, so Forge's replacement classes lost to the game's own).

`tests/server/test_chunk_restore_server.py` makes a chunk range backup of one chunk with a note (`/dragonbackup start chunks`) and checks its `chunk_range`, note and initiator with `list --json`, changes the note with `/dragonbackup note`, then changes a chunk inside and one outside a range, runs `/dragonbackup restore chunks` and `confirm`, and checks that only the chunk in the range went back and that the pre-restore backup holds only that chunk: Fabric 1.21.11 (overworld) and 26.3 (nether, `dimensions/minecraft/the_nether`), Paper 1.21.1 (nether in its own `survival_nether` folder) and 26.3 (overworld), NeoForge 1.21.1 (nether) and Forge 1.20.1 (overworld). On Fabric 1.21.11 it then undoes the restore with `/dragonbackup restore chunks <pre-restore backup>` (no coordinates). `tests/singleplayer/test_chunk_range_singleplayer.py` does the same in singleplayer on Fabric 1.21.11, with `/dragonbackup info` (note, the player's name), and checks that a change outside the range made after the pre-restore backup is kept.

Before 1.15, Minecraft runs RCON commands on the RCON thread instead of the server thread (this corrupts saves and can crash the server), so the harness types commands into the server console for those versions.

## 3. Singleplayer client tests (on demand, opens a game window)

```bash
python -m pip install -r requirements-dev.txt   # includes portablemc
DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer -v
```

`tools/harness/client.py` launches a real Fabric client with portablemc (offline account; downloads are cached) and drives it through `test-mods/autopilot-fabric`, a test-only mod that opens a world, types commands as the player, and leaves or quits on request. The test harness reads everything else from the client log (including `[CHAT]` lines the player sees) and from the world files. Never install the autopilot in a real game. Each test builds the jars it runs and takes them by their exact names (`project_jar`): builds of older versions, or of the mod's earlier name, stay beside them in `build/libs`.

`tests/singleplayer/test_fabric_singleplayer.py` backs up unsaved changes and checks that the player saw the messages, restores snapshot 0 with `/dragonbackup restore` and `confirm` (pre-restore backup, automatic shutdown, swap; the restore screen shows in between, never the title screen, which every singleplayer restore test checks), checks the restored world on disk, then relaunches, opens the restored world and saves and quits (catches hangs and chunk-load errors). It runs on the same versions as the server test (on macOS, 1.14-1.17 clients load the official GLFW 3.3.8 instead of the one in their LWJGL, as for Forge). `test_restore_closes_the_game_when_the_world_stays_in_use` (1.21.11) has the engine find the world in use as Windows can (its `.test-busy` switch): the game closes after the tries, the helper swaps the world in after it exits, and the next start says so. The autopilot opens and leaves worlds with the mod's own `SingleplayerCompat` variant and has its own variants only for sending commands (`CommandCompat`); for 26.x it builds from `src/unobf` in Mojang names with the mod's `mojang-compat` calls.

`tests/singleplayer/test_forge_singleplayer.py` runs the same scenario on Forge 1.7.10, 1.8.9, 1.10.2 and 1.12.2 clients (`test-mods/autopilot-forge-1710`, `test-mods/autopilot-forge-1122`, and `test-mods/autopilot-forge-1102`, which builds the 1.12.2 autopilot for 1.10.2 and 1.8.9). On macOS the harness starts 1.8-1.12 clients and 1.5.2 through a small Java wrapper that drops `-XstartOnFirstThread`, which portablemc passes for every version: with it, Forge 1.12.2 (LWJGL 2) has no usable OpenGL context (`glGenLists returned an ID of 0`), and Forge 1.5.2's setup window (AWT, on the main thread) never closes. 1.6 and 1.7 keep it: without it, LWJGL 2.9.0 can crash creating their window. On Apple Silicon, clients of 1.13-1.18 that need Java 16+ (which runs natively) get LWJGL 3.3.1 through portablemc's `--lwjgl`, since their own LWJGL 3.2 has no arm64 libraries.

`tests/singleplayer/test_commands_singleplayer.py` checks the commands' edge cases on Fabric (oldest, 1.20.1, newest) and Forge 1.7.10 and 1.12.2: the first world opened says once that backups inside the game folder go with it if a launcher deletes the pack; a world without backups says so; `help` comes a page at a time, and `help <command>` (or `<command> help`) explains one; `cancel` stops a running backup (no snapshot, and the next backup works) and drops a `start all` waiting for confirmation; `restore cancel` drops a restore waiting for confirmation and stops one being prepared (the world stays open); a restore waiting for confirmation is forgotten when the world closes; `start chunks mark` with two `/dragonbackup mark` (and a `tp` between them) backs up the chunks between where the player stood; and after a restore, the world it replaced is named in chat, queued by the next backup and deleted by the one after. On Fabric it saves the closed chat to `tmp/screenshots/commands-<version>/`.

`tests/singleplayer/test_progress_singleplayer.py` turns the progress bar on, checks that `/dragonbackup status` gives a running backup's progress, restores, and checks that a scheduled backup with `/dragonbackup quiet on` says nothing in chat (the oldest and newest Fabric targets and 1.20.1). The bar above the hotbar is not in the client log, so the test saves screenshots during the backup and the restore to `tmp/screenshots/progress-<version>/` for a person to look at: `TestClient.screenshot` asks the autopilot to take one as F2 does (the game's own picture, never the rest of the screen; Fabric autopilots only).

`tests/singleplayer/test_fabric_multiplayer.py` starts a dedicated server and joins it with a real client as a normal player: `/dragonbackup` must be refused until the player is made an operator (1.14.1, 1.21.5, 1.21.10, 1.21.11, 26.3, covering each version of the operator check; the harness turns off the whitelist that 26.x servers enable by default). A 1.14 client joins from the title screen once its resources have loaded (the autopilot's `connect`): given the server at launch, it joins while its block models are still loading and crashes drawing a block without one, every time on slower machines.

`tests/singleplayer/test_fabric_lan.py` checks who may use `/dragonbackup` on a singleplayer world opened to LAN, with two real clients on one computer (the guest joins over TCP, the host plays in memory): the host may, without cheats; a player who joins may not, unless the host opened the world with commands allowed, which on LAN is the only way to make players operators (`/op` is a dedicated server command) and gives guests Dragon Backup level 2, or gave them a level with `/dragonbackup op` (on 1.21.11: level 2 lets the guest see their status but not restore; `deop` and `op ... default` take it back). The autopilot opens the world to LAN (`lan`, Minecraft 1.21.2+, with authentication off for the offline test accounts) and can run commands as the server (`server_command`); 1.14.1 and 1.18.2 check the host alone. `tests/singleplayer/test_host_without_cheats.py` checks that the host may back up without cheats on Forge 1.6.4, 1.7.10, 1.8.9 and 1.12.2, Forge 1.20.1 and NeoForge 1.21.11 and 26.3, whose host checks use other calls.

### Environment restores

`tests/server/test_fabric_server.py::test_backups_move_when_backup_store_changes` (1.21.11) backs up, changes `backupStore` to an absolute path outside the server folder and starts the server again: the backups move into a folder named after the server folder (with `DRAGONBACKUP_OTHER_DRIVE`, copied, the old folder queued at the next backup start and deleted at the one after), and the next backup continues them. `tests/server/test_fabric_server.py::test_a_store_outside_the_game_folder` (1.21.11) sets `backupStore` to an absolute path outside the server folder (on another drive with `DRAGONBACKUP_OTHER_DRIVE`, where the restore's folders can only be copied): the backups, the environment's too, go there, a world restore works (staged on that drive, so the swap copies the world across), the server folder gets no `dragon_backups`, `engineMemoryMB` reaches the engine as `-Xmx`, and the world's copy leaves out a cache and a `DO_NOT_SEND` folder, as its backup does.

`tests/server/test_fabric_server.py::test_world_and_environment_restore_on_dedicated_server` (1.21.11) and `test_bukkit_server.py::test_world_and_environment_restore` (Paper 1.21.1 with split world folders, and 26.3) restore a world together with its environment in game: the world is the restored one (on Fabric, a region file written after the snapshot must not leak into it), the environment comes back, and Dragon Backup's settings and an unloaded world stay as they are.

`tests/server/test_fabric_server.py::test_environment_restore_on_dedicated_server` backs up a server's environment, changes a config file, deletes a file from `mods/` and adds a new file, runs `/dragonbackup restore env 0` + `confirm`, and checks after the deferred swap that the environment matches snapshot 0, the world and the backup stores survived (both stores must pass `verify all --deep`, including the pre-restore backup), and the server starts again (every Fabric version above; NeoForge and Forge 1.20.1 in `test_forge_family_server.py`; Forge 1.7.10, 1.8.9, 1.10.2 and 1.12.2 in `test_forge_server.py`; Paper and Purpur in `test_bukkit_server.py`).

`tests/singleplayer/test_environment_singleplayer.py` does the same in singleplayer on Fabric 1.21.11 and 26.3, NeoForge 1.21.1 and 26.3, and Forge 1.20.1: the game closes completely for the restore, a helper swaps the files after the process exits, the world is backed up first (`backupAllWorldsBeforeEnvironmentRestore`), and the game starts again and opens the world.

## 4. Large real-world series

```bash
python3 tools/run_series.py --preset lotr-1710        # 7 snapshots, ~6 GB modded singleplayer world
python3 tools/run_series.py --preset the-1710-pack    # 7 snapshots, ~8 GB modded server world
python3 tools/run_series.py --environment ENV_DIR WORLD0 WORLD1 ...
```

Backs up every snapshot, runs `verify all --deep`, restores the newest and compares it exactly; results are appended to `tmp/series-report.txt`. `--src` tests another source tree (e.g. a frozen copy while you keep editing); `--engine java` runs the Java engine instead (`--threads N` to vary its parallelism).

Series too large to keep on disk go through `tools/ingest_series.py` instead, one snapshot
at a time: each is downloaded (the next one in the background; Google Drive links work),
extracted, backed up with the Java engine, validated quickly and fully, restored and
compared with the original including the compressed chunk bytes, then deleted. Only the
store stays, and it can restore any snapshot later. Rerunning resumes after the snapshots
already in the store. (The CLI's `import` command does the same for users, without the
download-site handling and the per-snapshot statistics this script records.)

```bash
python3 tools/ingest_series.py --name NAME URL_OR_ARCHIVE_OR_DIR ...   # oldest first; store in Sample Worlds/Tests/NAME
python3 tools/ingest_series.py --name NAME --sources-file LINKS.txt --discard-store   # one link per line; keep only the results
```

Two more scripts check stores across time:

```bash
# A world opened on each newer Minecraft version and backed up after each, into one store
# (natural: only loaded chunks rewritten; forced: --forceUpgrade), against first backups
python3 tools/upgrade_series.py WORLD 1.14.1 1.16.5 1.18.2 1.21.11 --name NAME
# A store rebuilt snapshot by snapshot with the current engine, each restored exactly
# (a store created before format 9: --source-cli OLD_CLI_JAR, an earlier engine reads it)
python3 tools/rebuild_store.py STORE --out tmp/rebuilt/NAME
# Diff thresholds compared on the same snapshots: store size, backup, restore, verify times
python3 tools/threshold_sweep.py W0 W1 W2 ... --thresholds off 0.3 0.5 0.7 0.9 --out tmp/sweep/NAME
# Hours of backups by the mod on a Fabric server while the world changes (large changes
# every fifth round; with --players, fake players from Carpet roam, mine and build); then
# deep verify, sample restores, the newest opened again
python3 tools/soak.py --hours 8 --players 3
# Kills at random moments, over and over: the engine during backups, restores, deletes and
# removes; a server or a singleplayer game (and its engine or restore helper) during backups
# and world and environment restores. Stores must verify, and worlds and game folders be
# wholly old or wholly restored, never mixed
python3 tools/kill_loop.py engine --rounds 150
# macOS: also cut the power of the disk holding the store (each kill, and half the commands
# that ran whole right after they end): no snapshot the engine said it made may be lost
python3 tools/kill_loop.py engine --power --rounds 150
python3 tools/kill_loop.py server --rounds 30
python3 tools/kill_loop.py singleplayer --rounds 12      # a game window opens
# The mods' time-left estimate on a large first backup and its restore: within a factor of 2 (2.5 under 30 s)
python3 tools/progress_check.py WORLD [--environment GAME_FOLDER]
# macOS: the store, then the world, on case-sensitive APFS, HFS+, exFAT and FAT32 disk images,
# and the world copied there as the mods copy it before a backup (cloned where the filesystem
# can: APFS, Btrfs, XFS) (--big: a file over 4 GB restored onto FAT32, which must fail by name)
python3 tools/filesystems.py --big
# Linux: the same checks on FAT32, exFAT, Btrfs, XFS, ext4, NFS, sshfs (FUSE) and an SMB share that exists,
# and a world with a filesystem mounted inside it (sudo once to make and mount them, installing
# nothing: missing tools are unpacked into /srv/dragonbackup-test; down undoes it all)
sudo bash tools/linux_test_mounts.sh up --smb //HOST/SHARE   # --smb-options nobrl; --nfs-from-source
                                                              # builds unfs3 where no package has it
python3 tools/filesystems.py --big --mounted /mnt/dragonbackup-test/{fat32,exfat,btrfs,xfs,ext4,nfs,sshfs} \
    /mnt/dragonbackup-test/smb/dragonbackup-test --bind /mnt/dragonbackup-test/world-with-mount
sudo bash tools/linux_test_mounts.sh down
# macOS or Windows: folders a sync tool keeps in the cloud (iCloud Drive, OneDrive, Google
# Drive, Dropbox): an empty folder in each; also store round trips through online-only files,
# an online-only world, and a restore swap there
python3 tools/cloud_folders.py FOLDER... [--world WORLD]
# The same in game (a game window opens): the game folder and its backups in each synced folder,
# with the world local, then online-only (os.pathsep between folders)
DRAGONBACKUP_CLIENT_TESTS=1 DRAGONBACKUP_CLOUD_FOLDERS=FOLDER:FOLDER python3 -m pytest tests/singleplayer/test_cloud_folder_singleplayer.py -s
# Modpacks updated in a store's life: popular CurseForge packs (their server packs) run with
# the mod at an older version, backed up, moved to the newest version of the pack, backed up
# again; stores deep-verified, each world snapshot restored exactly. Needs a CurseForge API key
# (CURSEFORGE_API_KEY, or CURSEFORGE_ORGANIZATION_KEY in tmp/.env); 5-30 minutes and 1-4 GB a
# pack; the report names the packs (tmp/modpacks/). The packs' mods
# run in a sandbox on macOS only; elsewhere --unsandboxed is required (a machine or VM with
# nothing else on it). long_run.py's step modpack-series (10 of the top 100) runs only when named
python3 tools/modpack_series.py --top 20 --list                 # the packs and versions, no download
python3 tools/modpack_series.py --top 50 --sample 10 --seed 1     # an overnight run (macOS)
python3 tools/modpack_series.py --top 50 --sample 10 --unsandboxed # the same on Linux or Windows
# Mod jars of a pack's eight releases through the engine only (no mod runs, so on any OS):
# each backed up into one store, the store deep-verified, every release restored exactly.
# Same key; about 10 GB of downloads (deleted as it goes) and 15 minutes
python3 tools/jar_series.py [--versions 8] [--heap 1024m] [--cache DIR]
# How much slower the engine's zlib port is than Java's zlib on this machine (levels 6 and 9,
# on the chunk corpus and the engine's own jar; more jars or region files may be given)
python3 tools/zlib_speed.py [FILE_OR_FOLDER ...]
# Damaged and crafted copies of a small store (bytes changed or cut in store.db, manifests and
# payloads; rows' data and numbers replaced; streams that inflate to a gigabyte; paths leading
# out of the folder), each run through verify --deep, a restore and an edit with a 256 MB heap:
# flags crashes other than a clean refusal, hangs, files written outside, and damage that
# verify --deep let through to a restore (about 1 s a case with 4 workers)
python3 tools/fuzz_store.py --cases 1500
```

They only read their sources and report times, sizes and exact restores. The tools never
list or copy folders named `*DO_NOT_SEND*` or `*DO_NOT_SHARE*` (`tools/sensitive.py`).

### Everything in one run

`tools/long_run.py` runs the long tests one after another, overnight or before a release, on
macOS, Linux or Windows: the engine tests, the Java unit tests, the update chains, the
threshold sweeps, the large series, the soak, and the server and client matrices. It keeps
the machine awake, goes on after a failure, reruns a failed in-game test once by itself
(reported as "passed on rerun"), skips a step whose sample worlds are not on this machine,
and writes a log per step and a summary into `tmp/overnight/<date>-<time>/`, appending it
to `docs/test-results.md` (gitignored). What matters from a step's own folder is on the top
level too (the soak's per-backup ticks in `soak-lag.log`, the update chains' tables at the
end of their logs), so the large folders (`soak/`, `upgrade-*/`, `modpack-series/`) can be
left behind when moving results between machines.

```bash
python3 tools/long_run.py                     # everything
python3 tools/long_run.py --list              # the steps and their groups
python3 tools/long_run.py soak client         # only these groups or steps
python3 tools/long_run.py --skip client       # all but these
python3 tools/long_run.py --soak-hours 8 --soak-players 3
python3 tools/long_run.py client --pytest-args "-k forge-1.19"
python3 tools/long_run.py --rerun-failed tmp/overnight/2026-10-27-2200   # only what failed there
```

Disk space: the run keeps 2 GB free (`--keep-free-gb`) on each disk its steps write to (the
checkout, the temporary folder, the harness's cache and Gradle's). A step that writes several
GB of its own at once (`filesystems` and `jar-series` about 4 GB at most, measured;
`modpack-series` up to about 6 GB for the largest packs) is skipped when they
would not fit, and any step that brings free space below what is kept is stopped (reported
as interrupted, so `--rerun-failed` runs it whole) and the folder it was given to work in
(`--work`) deleted. The game tests delete each test's temporary folder once it has passed
(with `--lean`, failed ones too: their logs are in `failure-logs/`), and the harness each
JDK archive once unpacked. The first run on a machine fills the
caches: about 30 GB of game versions, loaders and server jars in
`~/.cache/dragonbackup-harness` and 20 GB in `~/.gradle` for every step (the client step
alone, about 15 GB). On a small disk, put them elsewhere with `DRAGONBACKUP_HARNESS_CACHE`
and `GRADLE_USER_HOME`, keep to fewer versions (`--pytest-args "-k ..."`), or run with
`--lean`: before each in-game test and each step, cached games, servers and loaders go,
oldest first, while less than 6 GB (`DRAGONBACKUP_LEAN_FREE_GB`) is free, or than a step
says it writes (`disk_gb`) and the 2 GB kept, whichever run downloaded them; then the mod
projects' Gradle outputs (`build/` and `.gradle/` of each but `core`: each version's
decompiled game, hundreds of MB a project), and Gradle's Minecraft caches last (the next
loader build makes both again, in minutes). `python3 tools/harness/lean.py --list` shows what the caches hold, and
`--free-gb N` deletes until N GB is free. On a Mac with Time Machine, its local snapshots keep
the space of every file deleted after they were taken, the steps' downloads and copies too,
counted as used: when a step lacks room, the run says how many there are (`sudo tmutil
thinlocalsnapshots / 999999999999 4` frees that space).

`--rerun-failed` reruns only steps that failed, stopped or never started in that run (also
one killed before it wrote summary.json, by closing its window); a step added since then
needs its own run (name it).

A failed server or client test leaves its folder in `failure-logs/<step>/` of the run (in
`<step>-rerun/` when the rerun of the failed tests fails it again): the failure as pytest
reports it (written at once, so a run stopped early keeps it), and the harness's, the game's
and the restore helpers' logs, with a thread dump of a game that never got ready.
`generate-series` makes the generated series the later steps use, on a machine that does
not have them yet (it does nothing where they are).

On Windows the run also has the `os` group: `windows` runs the engine tests that need a real
machine (`tests/ci/test_windows_machine.py`: links the user may not make, junctions, alternate
data streams, long paths, a drive mounted in a folder; with the link and name tests), and
`windows-speed` (`tools/windows_speed.py`) times a backup, deep verify and restore of a world.
Run the long run without administrator rights, so the link tests see what most users can do.
Some parts need an administrator and run on their own, from an elevated prompt:

```bat
python -m pytest tests/ci/test_windows_machine.py -q -rs -k "mounted or fat32"    &REM the FAT test runs on FAT32 and exFAT (-k exfat: exFAT only)
reg add HKLM\SYSTEM\CurrentControlSet\Control\FileSystem /v LongPathsEnabled /t REG_DWORD /d 0 /f
python -m pytest tests/ci/test_windows_machine.py -q -rs -k "260"    &REM [long-paths-off]; then /d 1 to turn them back on
python -m pytest tests/ci/test_symlinks.py -q -rs    &REM the link tests, where links can be made
python tools/windows_speed.py --exclusion    &REM as is, then with the folders excluded from Defender
```

Steps for one machine only (for worlds of your own, say) can
go in a Python file you create and pass with `--steps-file`; the docstring at the top of
`tools/long_run.py` gives its form. Such a step can be opt-in: left out unless named, and
naming only opt-in steps (or their groups) runs them after everything else.

### Long runs on Windows and Linux

1. Install Git, curl, 7-Zip, Python 3.12 or newer (then `pip install -r requirements-dev.txt`), and
   Java 25 or newer (Temurin; the Minecraft 26 builds need it). If the Java found first is
   older, the runner uses a newer one it finds installed, or downloads Java 25. The legacy
   Forge builds also need Java 8 and 17; the harness downloads the Java each Minecraft
   version needs for its own runs (on macOS 10.15 and older, Temurin 8u472, 17.0.17 and
   21.0.9, as later builds need macOS 11, and for clients of Java 8 versions Mojang's own
   Java 8: under a Java 8 built for 10.15, LWJGL 2 setting up its window off the main thread
   stops the game).
   On Linux, 7-Zip and bsdtar come as packages (Debian or Ubuntu: `sudo apt install 7zip
   libarchive-tools`; older releases call 7-Zip `p7zip-full`): GNU tar reads none of the
   source archives, and bsdtar is what reads `.rar` (zips work without either; the runner
   says when both are missing). macOS 10.15's bsdtar is too old for RAR 5: there, install
   7-Zip from 7-zip.org (its `7zz` reads RAR; Homebrew's does not).
   On Windows, also turn on long paths once, as administrator (mods can nest a world's
   files deep enough for paths over 260 characters, which Python cannot read otherwise; the
   runner says so when they are off): `reg add HKLM\SYSTEM\CurrentControlSet\Control\FileSystem /v LongPathsEnabled /t REG_DWORD /d 1 /f`.
2. Clone the repository and build once: `cd core`, then `gradlew.bat cliJar` (Windows) or
   `./gradlew cliJar`.
3. Copy the sample worlds you want tested into `Sample Worlds/` (they are not in the
   repository); steps without theirs are skipped.
4. Turn off sleep and the screen lock while it runs (the runner asks the system to stay
   awake, but a policy or a laptop lid can override that). Client tests open game
   windows: on Linux they need a desktop session, or `xvfb-run python3 tools/long_run.py`
   on a machine without one (over ssh without either: `--skip client`).
5. Run `python tools/long_run.py` from the repository's folder and leave it.

Pre-1.2 formats have no official server jars, so `tools/harness/make_legacy_worlds.py` converts the generated 1.7.10 series into McRegion (`.mcr`) and Alpha chunk-file worlds for testing.

## 5. Manual testing in game

Still useful for anything the scripts don't cover yet: pause behavior, hardcore/no-cheats permissions, multiplayer with several players, modpacks.

## Tools for manual checks

| Tool | Purpose |
|------|---------|
| `tools/compare_worlds.py A B` | Compare two worlds at the level restores guarantee (chunk NBT, timestamp tables, file bytes; `--exact` compares compressed chunk bytes). |
| `tools/bench.py` | Backup/validate/restore timing and store size on the sample series; `--compare OLD NEW` prints a before/after table. Run it before and after changes to the engine. |
| `tools/build_fabric_matrix.py [versions]` | Compile or build the Fabric mod for any entries of the CI matrix. |
| `core/dragonbackup --store STORE verify all --deep` | Rebuild every stored version and check its content hash. |
