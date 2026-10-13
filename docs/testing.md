# Testing

Testing runs in layers, from fast checks that CI runs to real Minecraft servers. Automated layers should catch data-integrity problems before anything is tested by hand in game.

## 1. Engine tests (CI, about 5 minutes)

```bash
(cd core && ./gradlew test cliJar)            # the engine's unit tests, and the command-line tool
python -m pip install -r requirements-dev.txt
python -m pytest                              # tests/ci: the command-line tool on real worlds
```

CI runs both on Linux and Windows (`engine-tests` job in `.github/workflows/build.yml`), and on macOS when started by hand (see [CI](#ci)). The Python tests run the command-line tool (`tools/java_cli.py`); they build their worlds from `tests/fixtures/corpus` with a small library for world files (`tools/mcdata`: NBT, region files, chunk compression, block palettes) and read manifests with `tools/storeinfo.py`.

The unit tests (`core/src/test`) cover, besides hashes, ignore patterns and the formats' building blocks:

- **Diff engine** (`DiffTest`): every chunk pair and LZ4 chunk pair in the fixtures diffs and rebuilds exactly (compressed bytes too), diffs between unrelated chunks of each version verify (worst case), every corpus chunk canonicalizes and re-encodes exactly, NBT round trips of every corpus chunk and file, real `level.dat` versions, and targeted cases (type changes, key reordering, `-0.0`, empty keys, raw strings, NBT file containers and gzip from other programs, entities aligned by UUID, block entities by position); palette packing matches a reference implementation for every bit width, and follows `DataVersion` (continuous before 1.16, padded from 1.16).
- **Stored layouts** (`StoreFormatsTest`): diff paths and the compact layout round trip, the dictionary and format 2 decoding, payload deltas, re-saved chunks' fields in both chunk layouts and their rows, which formats count as already compressed, when full versions are deflated, the default restore rules, and which manifest entries a restore writes nothing for (so a Windows name check skips them).

`tests/ci/` covers:

- **Test library** (`test_nbt.py`, `test_lz4.py`): `tools/mcdata` parses and writes every corpus chunk and NBT file byte-identically (tests change chunks with it), and its LZ4Block round-trips and reproduces both of lz4-java's compressors (Java and native library) on the fixture chunks; LZ4 worlds back up and restore byte for byte, also when written by lz4-java's native library (their diffs record that compressor). The engine's `Lz4Block` is checked against what lz4-java 1.8.0 and 1.10.1 wrote with each compressor for 312 inputs (`CoreFormatsTest`).
- **End to end** (`test_end_to_end.py`): builds two world versions from the corpus, backs both up through the CLI, restores each snapshot and requires a byte-exact match, validates, and checks that `verify --deep` catches a corrupted store. A second test backs up all 8 snapshots of each series fixture and requires multi-layer diff chains to exist and restore exactly. Another checks that a snapshot identical to the previous one shares its payload file. Another covers region files that are too short or have a chunk cut off: they must come back byte for byte, also when they turn into readable region files or back. Another stores a file over 64 MiB in an environment (with a 96 MB heap, so it must never hold the file whole) and checks that a changed byte stores one new part and an unchanged file none, that it restores byte for byte and `verify --deep` finds a damaged part, and that the large file and a world left in the environment get warnings.
- **Import** (`test_import_command.py`): `import` takes a server folder, a zip written with Windows separators and a tar.gz served over HTTP, with `--restore-check`. The sources must be untouched, the temporary copies gone, the ignored `backup/` folder reported, and every snapshot must restore exactly. It also checks that a rerun imports only new sources, that a snapshot whose source no longer matches stops the import, that a source holding two worlds needs `--world`, that sources named alike are ordered by save time with ties broken by chunk save times (warning only when the given order decided) and identical copies reported as unchanged, that `--environments` pairs server folders with worlds by position (gaps, leftovers and `--environment` standalone ones included), without the worlds, as linked and checked environment snapshots that a rerun finds again, that an environment can come from the world's own archive and from an environment sources file with gaps, and that zip links (one in ZIP64 form) are ordered by save time through byte ranges, with a clear error when the server sends none, and that zips that are cut off or empty are named with the reason before anything is imported (or skipped and reported with `--skip-unreadable`, which keeps the readable half of a world and environment pair) and a world folder given as its own environment is refused, that a large environment file is stored in parts and restore-checked, and that sources sharing a name are named after the folders where their paths differ (also unit-tested in `ImportLabelsTest`).
- **Chunk hashes** (`test_chunk_hashes.py`): full chunk versions carry the hash of their compressed bytes and diffs the hash of their NBT; chunks recompressed with the same NBT count as unchanged; undecompressable chunks are kept; `verify --deep` catches a changed byte; a store from a newer format is refused.
- **Diff dictionary** (`test_diff_dictionaries.py`): every new diff uses the built-in dictionary and names its base by version; the shipped dictionary files are unchanged (pinned hashes) and the jar carries them; format 3 and format 2 diffs (`tests/fixtures/legacy-diffs.json.gz`, written by the engine of that time) stay readable; a restore refuses a diff that no longer matches its hash and names the chunk and versions.
- **Chunk range backups** (`test_chunk_range_backup.py`): a backup of a range spanning two region files, from a source holding only those chunks, lists the range's chunks (one of them removed) with the rest of snapshot 0, is made by `mod-backup` from a copy of only those chunks and validated against it, restores whole as snapshot 0 with the range's chunks (and `validate` checks that whole world), puts its chunks back with `restore-chunks` (warning about chunks beyond it), and the next full backup restores exactly; two overlapping range backups of different world versions, made with `backup --from` from the whole world, on top of a full backup, restore whole (each validated) with each chunk from the latest snapshot whose range holds it, and out-of-range chunks keep the full backup's re-saved values; `complete-restore-swap` applies a `prepared_chunks` restore to a closed world, keeping everything outside the range and the original region files; notes are set, replaced (also with values starting with `-`) and removed with `note`, and `list --json` shows them with the initiator.
- **What a restore keeps** (`test_restore_preserve.py`): after an environment restore Dragon Backup's settings (`config/dragonbackup/`, `plugins/DragonBackup/`, `dragonbackup-ops.json`) are the current ones, restored ones the folder no longer had are removed, the store is carried over, `cache/` is dropped and other backed-up files come from the snapshot; after a world restore the world's `dragonbackup-ops.json` and a path named in the world's own restore rules are as they were (absent stays absent). `complete-restore-swap` of an environment snapshot that holds old copies of the worlds (a custom level name, a plugin world, `saves/`) keeps every current world whole; restoring a world with the environment gives the restored world without files written since. A folder a user's rule leaves out of backups (`bluemap/`), other mods' `backups/` and `saves/` (even while a rule lets it into environment backups) replace an older snapshot's copies whole, with nothing merged. The swap uses the environment rule files the mod names in the state (in `config/dragonbackup/` or `plugins/DragonBackup/`), not the world rules, and ignores a kept path with `..`.
- **Restore paths** (`test_restore_safety.py`): a snapshot naming `../`, `sub/../../`, an absolute path or a drive is refused by `restore` before anything is written.
- **Re-saved chunks** (`test_resaved_chunks.py`): chunks saved again with only `LastUpdate`/`InhabitedTime` changed keep their stored version and get one row per region and snapshot (top-level and `Level` chunk layouts, on top of full versions and of diffs, values carried over unchanged snapshots); every snapshot validates and restores exactly; a damaged or missing row fails `verify` and the restore; `restore-chunks` writes a re-saved chunk's values. `test_chunk_restore.py` checks that oversized chunks (`.mcc` files) are stored as chunks and diffed, not as file copies. Chunks compressed by another zlib than Java's are still diffed and restore with the same data (the backup warns once in its log), and chunks saved with another compression type (LZ4 and back) are diffs whose rows record the type, restoring with the compression they had.
- **Names across systems** (`test_backslash_names.py`): a backslash in a name is kept, stores carried from Linux or macOS keep working on Windows, names Windows cannot hold are refused by name there, zips use `\` as a separator only when no name has `/`, and stores from the earliest Windows versions (backslash separators in keys, no `keys_exact`) restore and validate; `remove` reads early Windows keys as folders and keeps a version another snapshot names under them, and removing a folder keeps a name with a backslash.
- **File storage** (`test_file_storage.py`): store format 8. Logs stored as append diffs, configs compressed, copies shared (by hash for the same path, by bytes for another); a renamed log stored as an append diff of the file it was, and a copy of an append diff as an empty one; a hash match with different bytes is not used; damaged compressed data fails `verify --deep`; versions stored before format 8 still serve as bases. A log over 64 MiB (with a 96 MB heap) is stored in compressed parts, then as append diffs while it grows by at most a part, and in parts when it grows more or changes in the middle; every snapshot restores exactly and a damaged append diff fails `verify --deep` and the restore; an unchanged empty file keeps its version. Each snapshot is restored, validated and verified.
- **What backups leave out** (`test_ignore_rules.py`): environment rule files (with negation), a world's own rules and the defaults (caches, other mods' backups), a negated rule overriding a default, a store inside the folder, saved logins, `estimate-size`, and what `restore-preserve-ignored` carries over (and drops, also inside a folder it keeps).
- **Private data** (`test_private_data.py`): store format 9. Manifests and shared logs hold no absolute path and no initiator (they are in `private/`, and `list --json` still shows them to the owner); a store copied without `private/` restores with its linked environment, a moved one follows its relative links and records the new path; a format 8 store is upgraded (manifests split, `logs/` merged into `private/logs/`); validation leaves out what a snapshot's edits list.
- **Store editing** (`test_store_editing.py`): `find` reports every stored version holding a player's UUID, as an int array in a chunk (also in a diff version that inherits it) and a player file, as most/least longs in `level.dat`, as text in a log and in a file name, with the snapshots using each version, but not another player's; with or without dashes, any case; a text search is case-sensitive unless `--ignore-case`. `remove` takes a player's file and the logs out of every snapshot and leaves neither name nor content in the database, its write-ahead log or the payloads (`find` finds nothing); removing from some snapshots keeps the versions the others name; a version built on a removed one is stored whole first: a log's append diff, a copy with the same content, a renamed log that grew, a chunk diff, and a file over 64 MiB stored in parts; removing whole region files deletes their rows and region entries; every snapshot verifies and restores exactly afterwards; a dry run changes nothing; `remove` refuses to start while the write lock is held. `rewrite` replaces a player's UUID in a chunk's diff chain, `level.dat`, a player file (renamed), a log and a gzip log, so `find` finds only the new one, every snapshot verifies and restores as the world written with the new UUID would, records what changed, and still validates against its own world, and the next backup of that world stores it as it is; a text is replaced with the logs' append diffs kept; a file over 64 MiB is rewritten as it streams (the UUID across a read boundary); a renamed file keeps a copy with the same content working; a dry run changes nothing. Removing a log from one snapshot, or a region file from one snapshot, leaves the deleted version as a placeholder and computes the version built on it again (nothing stored whole); `delete` removes snapshots (their private files too), every remaining one verifies and restores exactly, the latest snapshot's number is not used again, and an environment snapshot a world snapshot links to is kept unless that one goes first; compacting is skipped with a warning without room on the disk, and otherwise leaves no free pages in a store without auto-vacuum; `rewrite` stays within a 64 MB heap on twelve versions of a 6 MB log (it ran out of memory before) and deletes the parts a large file no longer uses; `find` and `rewrite` take regular expressions (with groups), any case, and random replacements that stay one per match and keep its shape, and look inside zip files (entry names and contents, stored entries kept stored). A zipped world over 64 MiB is searched and rewritten as it streams: entry names, a region file's chunks, `level.dat`, and an entry too large to hold; a placeholder is an empty diff of its nearest kept ancestor in the diff tree, and deleted versions nothing is built on keep their places, so later backups' versions get the bases they would have had (checked by decoding the bases with the engine); deleting the snapshot where chains start leaves each chain's full version in place holding the next version (every row keeps its place and base, the dry run counts the same, the next backup's version goes where it would have); deleting a middle snapshot changes only versions saved from it on (the unchanged chunk and file keep their rows), stores nothing whole and makes the store smaller.
- **Other commands the mods run** (`test_mod_commands.py`): `restore-files` with names and patterns, file permissions kept by restores, the world swap after a restore (one folder, and Bukkit's several), and temporary copies queued and deleted (`advance-tempcopy-queue`) or pruned.
- **Command-line help** (`test_cli_help.py`): every command has a help page (`help COMMAND`, `--help`, `-h`), usage errors exit with 2, commands that read a store create none and change nothing in one from an older format (no upgrade, no log) or on read-only media, and `restore` takes `latest`.
- **CI areas** (`test_ci_areas.py`): which CI jobs a set of changed files runs (`tools/ci_areas.py`).
- **File retries** (`test_file_retries.py`, and `FileOpsTest` in `core/`): deletes survive files appearing mid-delete (Finder's `.DS_Store`), and renames wait for a file another program holds open (Windows).

### The fixture corpus

`tests/fixtures/corpus/<version>/` holds about 5 MB of real chunks, chunk pairs, NBT files and *series* (the same chunk across all 8 snapshots of a generated series, so the end-to-end test exercises multi-layer diff chains). It is extracted from the throwaway `Sample Worlds/Tests/*` worlds and the generated series by:

```bash
python3 tools/build_test_corpus.py
```

Add a version by adding its sample world(s) to `SOURCES` in that script. Only use throwaway worlds: the corpus is committed to git.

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

`tests/server/test_forge_legacy_server.py` runs Forge 1.6.4 and 1.5.2 servers with a custom `level-name`. These versions have no `/setblock`, so the unsaved change is the world time, which reaches `level.dat` only if the mod flushes the world. For 1.5.2 the harness puts FML's libraries in `lib/` itself (FML would try to download them from a site that no longer exists), including `deobfuscation_data_1.5.2.zip` from the Internet Archive, checked against the SHA-1 in Forge's own jar. `tests/singleplayer/test_forge_legacy_singleplayer.py` drives 1.6.4 and 1.5.2 clients (`test-mods/autopilot-forge-legacy`, built by `forge-legacy`'s `autopilotJar` task) through a backup and an in-game restore that leaves to the title screen and reopens the world. portablemc's copy of these client jars carries no Mojang signature, so the harness passes FML's `-Dfml.ignoreInvalidMinecraftCertificates=true`; on macOS it supplies LWJGL 2.9.0's own native library. The 1.5.2 client is skipped on macOS, where LWJGL 2.9.0 cannot create its window (an AWT canvas).

`tests/server/test_bukkit_server.py` runs the Bukkit plugin on Paper (downloaded from PaperMC's API, SHA-256 checked) with `level-name=survival`. On 1.21.1 it changes blocks in the overworld and the nether (separate folders on Bukkit), backs up, checks that the snapshot holds all three world folders and that neither they nor an unloaded world folder leaked into the environment snapshot, then restores in game: the server stops and the helper swaps every folder back after the process exits, and the server starts again on the restored worlds. On 1.8.8 and 1.12.2 it backs up and checks the snapshot's folders. On 26.3 (one save folder holding every dimension) it runs the same flow as on 1.21.1, and on Purpur 1.21.11 (downloaded from Purpur's API, MD5 checked: the only checksum it publishes) and Spigot 1.21.1 (built locally with SpigotMC's BuildTools, since Spigot publishes no server jars; cached per version). `test_environment_restore` restores an environment snapshot in game on Paper 1.21.1 and 26.3, Purpur 26.3 and Spigot 1.21.1 and checks that plugins and configs went back while every world folder (including `survival_nether` and `survival_the_end` and a world the server never loaded) and a folder the plugin's environment rules leave out kept their newer contents.

`tests/server/test_forge_family_server.py` runs the NeoForge mod on NeoForge servers and the Forge 1.20.1 mod on Forge servers (both installed with the official installers, SHA-1 checked), for every version in the CI matrix and at both ends of each jar's range (NeoForge 1.20.3, 1.20.4, 1.20.5, 1.20.6, 1.21.1, 1.21.5, 1.21.6, 1.21.10, 1.21.11, 26.1, 26.1.2, 26.2 and 26.3; Forge 1.14.4, 1.15.2, 1.16.1, 1.16.5, 1.17.1, 1.18, 1.18.2, 1.19, 1.19.2, 1.19.4, 1.20, 1.20.1, 1.20.2, 1.20.3, 1.20.4, 1.20.6, 1.21.1, 1.21.5, 1.21.6, 1.21.10, 1.21.11, 26.1, 26.1.2, 26.2 and 26.3): backup of unsaved changes, in-game world restore (the swap runs when the loader reports the server stopped), a restart on the restored world, and an environment backup and restore. The backup test also plants old status files and checks that only the newest 20 successful ones are kept while a failure's file stays. `tests/singleplayer/test_forge_family_singleplayer.py` does the singleplayer flow on the same NeoForge and Forge versions (on macOS, 1.14-1.17 clients load the official GLFW 3.3.8 instead of the one in their LWJGL 3.2, whose display-name lookup fails on recent macOS, an error Forge's early loading window, 1.16.1 and 1.17.x turn into a crash; the Forge autopilot is built for the version it runs on, since sending commands changed within the 1.19 range) with their autopilots (`test-mods/autopilot-neoforge`, `test-mods/autopilot-forge-modern`, built by `forge-1165`, `forge-1202` and `forge-12111` for their versions; Forge 1.20.3's client is skipped on macOS, where Forge 49.0.x exits at startup even without mods); both loaders write the game log only to `logs/latest.log`, which the harness follows. Clients start through `tools/harness/portablemc_run.py`, which supplies the `{ROOT}` installer variable NeoForge 26.x needs and portablemc lacks.

`tests/server/test_chunk_restore_server.py` makes a chunk range backup of one chunk with a note (`/dragonbackup start chunks`) and checks its `chunk_range`, note and initiator with `list --json`, changes the note with `/dragonbackup note`, then changes a chunk inside and one outside a range, runs `/dragonbackup restore chunks` and `confirm`, and checks that only the chunk in the range went back and that the pre-restore backup holds only that chunk: Fabric 1.21.11 (overworld) and 26.3 (nether, `dimensions/minecraft/the_nether`), Paper 1.21.1 (nether in its own `survival_nether` folder) and 26.3 (overworld), NeoForge 1.21.1 (nether) and Forge 1.20.1 (overworld). On Fabric 1.21.11 it then undoes the restore with `/dragonbackup restore chunks <pre-restore backup>` (no coordinates). `tests/singleplayer/test_chunk_range_singleplayer.py` does the same in singleplayer on Fabric 1.21.11, with `/dragonbackup info` (note, the player's name), and checks that a change outside the range made after the pre-restore backup is kept.

Before 1.15, Minecraft runs RCON commands on the RCON thread instead of the server thread (this corrupts saves and can crash the server), so the harness types commands into the server console for those versions.

## 3. Singleplayer client tests (on demand, opens a game window)

```bash
python -m pip install -r requirements-dev.txt   # includes portablemc
DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer -v
```

`tools/harness/client.py` launches a real Fabric client with portablemc (offline account; downloads are cached) and drives it through `test-mods/autopilot-fabric`, a test-only mod that opens a world, types commands as the player, and leaves or quits on request. The test harness reads everything else from the client log (including `[CHAT]` lines the player sees) and from the world files. Never install the autopilot in a real game.

`tests/singleplayer/test_fabric_singleplayer.py` backs up unsaved changes and checks that the player saw the messages, restores snapshot 0 with `/dragonbackup restore` and `confirm` (pre-restore backup, automatic shutdown, swap), checks the restored world on disk, then relaunches, opens the restored world and saves and quits (catches hangs and chunk-load errors). It runs on the same versions as the server test (on macOS, 1.14-1.17 clients load the official GLFW 3.3.8 instead of the one in their LWJGL, as for Forge). The autopilot opens and leaves worlds with the mod's own `SingleplayerCompat` variant and has its own variants only for sending commands (`CommandCompat`); for 26.x it builds from `src/unobf` in Mojang names with the mod's `mojang-compat` calls.

`tests/singleplayer/test_forge_singleplayer.py` runs the same scenario on Forge 1.7.10, 1.8.9, 1.10.2 and 1.12.2 clients (`test-mods/autopilot-forge-1710`, `test-mods/autopilot-forge-1122`, and `test-mods/autopilot-forge-1102`, which builds the 1.12.2 autopilot for 1.10.2 and 1.8.9). On macOS the harness starts 1.8-1.12 clients through a small Java wrapper that drops `-XstartOnFirstThread`, which portablemc passes for every version: with it, Forge 1.12.2 (LWJGL 2) has no usable OpenGL context (`glGenLists returned an ID of 0`). On Apple Silicon, clients of 1.13-1.18 that need Java 16+ (which runs natively) get LWJGL 3.3.1 through portablemc's `--lwjgl`, since their own LWJGL 3.2 has no arm64 libraries.

`tests/singleplayer/test_fabric_multiplayer.py` starts a dedicated server and joins it with a real client as a normal player: `/dragonbackup` must be refused until the player is made an operator (1.14.1, 1.21.5, 1.21.10, 1.21.11, 26.3, covering each version of the operator check; the harness turns off the whitelist that 26.x servers enable by default).

`tests/singleplayer/test_fabric_lan.py` checks who may use `/dragonbackup` on a singleplayer world opened to LAN, with two real clients on one computer (the guest joins over TCP, the host plays in memory): the host may, without cheats; a player who joins may not, unless the host opened the world with commands allowed, which on LAN is the only way to make players operators (`/op` is a dedicated server command) and gives guests Dragon Backup level 2, or gave them a level with `/dragonbackup op` (on 1.21.11: level 2 lets the guest see their status but not restore; `deop` and `op ... default` take it back). The autopilot opens the world to LAN (`lan`, Minecraft 1.21.2+, with authentication off for the offline test accounts) and can run commands as the server (`server_command`); 1.14.1 and 1.18.2 check the host alone. `tests/singleplayer/test_host_without_cheats.py` checks that the host may back up without cheats on Forge 1.6.4, 1.7.10, 1.8.9 and 1.12.2, Forge 1.20.1 and NeoForge 1.21.11 and 26.3, whose host checks use other calls.

### Environment restores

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
