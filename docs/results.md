# Test results

What the latest long run showed, from worlds made or played for this project. It ran on a
12-core Apple M-series Mac (macOS, JDK 21) on 2026-11-30, unless a section says otherwise;
[testing.md](testing.md) says how to run each test. Longer measurements (speed by thread
count, years of copies of one server, the diff threshold, page size, jars) are in
[the engine's measurements](java-engine.md#measurements).

"Exact" means what [validation](validation.md) checks: every chunk, timestamp table and
other file restored as it was.

## Test suites

| Suite | Result | Time |
|---|---|---|
| Engine and command-line tests (CI's suite, 2026-12-10) | 712 passed, 10 skipped (checks for other systems or set-ups) | 22 min |
| Server tests: Fabric, Forge, NeoForge and Bukkit servers | 190 passed | 2.7 h |
| Client tests (singleplayer) | 134 passed, 2 skipped (no synced folders set) | 3.4 h |

The server and client tests start real games with the mod, back up, restore and check the
restored world in game; [versions.md](versions.md) lists the versions and loaders.

## Long-played worlds

Two modded 1.7.10 worlds of our own, 7 copies of each, backed up one after another into a
fresh store, then deep-verified, restored and compared with the newest copy.

| | World A (singleplayer) | World B (a server) |
|---|---|---|
| Copies | 7, 5.4-6.3 GB each, about 40 GB in all | 7 (hourly and monthly), about 47 GB in all |
| Newest copy | 3,766 region files, 1.18 million chunks, 59 other files | 2,211 region files, 1.16 million chunks, 7,793 other files |
| First backup | 3,521 MB in 10.5 s | 3,037 MB in 10.3 s |
| The 6 later backups | 624 MB added in all, 3.4-6.3 s each | 3,609 MB added in all, 5.3-31.4 s each |
| The same with diffs off | 703 MB | 5,615 MB |
| Store | 4,348 MB | 7,109 MB |
| `verify all --deep` | OK in 14.9 s | OK in 38.8 s |
| Restore of the newest | 11.2 s, exact | 68.4 s, exact |

World A's later copies are mostly new terrain, which any backup stores once, so diffs save
little there. World B's copies are months apart and rewrite many chunks: there diffs saved
2.0 GB of 5.6 GB. Hourly backups of a world in play change less between backups; the
soak below shows that case.

## Two hours of a server in play

`tools/soak.py`: a Fabric 1.21.11 server with the mod and three fake players who travel,
mine and build, backing up on its own schedule for two hours while the world is edited
between backups. Every fifth round made large changes (big fills and clones, placed
structures, TNT), at the spawn or at places farther out.

| | |
|---|---|
| Backups | 54, none failed, 10 of them after large changes |
| Store at the end | 214 MB, 116 region files |
| Added by the 53 backups after the first | 55 MB in all; 73 MB with diffs off |
| A typical backup | stored 11% of what it would have without diffs |
| Checks | `verify all --deep` OK; 6 snapshots restored exactly; the newest restore opened on the server again |

## Minecraft updates

A 94 MB vanilla 1.21.11 world of our own (15,594 chunks) opened in 26.1.2 and then 26.3, backed
up after each (`tools/upgrade_series.py`). "Natural" lets the game rewrite what it
touches; "forced" makes it rewrite every chunk, the worst case of an update.

| Step | Natural: added | Forced: added | Forced: backup time |
|---|---|---|---|
| 1.21.11, first backup | 56.5 MB | 56.5 MB | 1.1 s |
| 26.1.2 | 0.03 MB | 3.6 MB (every chunk a diff) | 5.0 s |
| 26.3 | 2.8 MB | 8.2 MB | 5.4 s |

Every step restored exactly. Generated worlds went the same way from 1.7.10 through 1.8.9,
1.12.2, 1.13.2 and 1.14.4, and from 1.16.5 through 1.17.1, 1.18.2, 1.19.4 and 1.20.1, also
exactly. 1.13 (blocks renamed)
and 1.18 (taller worlds) change chunks too much to diff, so those updates store most
chunks whole once.

## Cut off mid-command

`tools/kill_loop.py` kills the engine, the server or the game at a random moment of a
backup, restore or delete. After each kill the store must deep-verify and list only whole
snapshots. The engine loops used eight generated worlds, enlarged to about 95 MB each,
and restored every snapshot exactly at the end. The server and game loops used the 94 MB
world above: after each kill the game had to start and open the world, which had to
hold either its state from before or the restored snapshot, never a mix.

| Loop | Rounds | Cut off | Result |
|---|---|---|---|
| Engine | 150 | 103 | passed |
| Engine with a power cut (unwritten data lost) | 150 | 100, and 30 more cuts right after a command | passed |
| Server with the mod | 30 | 20 | passed |
| Singleplayer game | 12 | 8 | passed |

## Full disks and other file systems

- **A disk filling up** (`tools/full_disk.py`, the 94 MB world into a 400 MB disk image
  nearly full): each backup that ran out of space said the disk was full, and the store
  still deep-verified and restored its newest snapshot exactly. With the default reserve a
  backup was refused at once; with 30 MB kept free it stopped in time.
- **Other file systems** (`tools/filesystems.py`, disk images on macOS): a store, and
  separately a world, on case-sensitive APFS, HFS+, exFAT and FAT32, and worlds copied as
  the mods copy them (cloned on APFS), all restored exactly. A snapshot with a link restored
  onto exFAT and FAT32, which hold no links, named the link and restored the rest. A file
  over 4 GB restored onto FAT32, which cannot hold it, failed by name instead of being cut
  short.

## Not covered here

- Windows and Linux long runs: run by hand on other machines and not recorded in this form
  yet. CI runs the engine tests on both.
- Tested by players: a five-month hourly series on Windows is in
  [the engine's measurements](java-engine.md#five-months-of-hourly-backups).
