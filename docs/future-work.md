# Future work

Planned or considered, not yet done.

## Platforms

- **Folia** (Paper's multithreaded fork, about 0.7% of Bukkit-family servers): the plugin
  does not declare Folia support, so Folia refuses to load it. Supporting it means
  replacing the main-thread scheduling with Folia's region and global schedulers and
  reworking how saving is paused while a backup copies the worlds.
- **Minecraft versions without a jar yet**: Forge 1.9.4, 1.11.2 and 1.13-1.14.3, and
  NeoForge 1.20.2 (ModDevGradle cannot set up NeoForge 20.2); see
  [version coverage](versions.md).

## Backup size

See [size-ideas.md](size-ideas.md): lossless improvements (files other than chunks stored
by content, compressed, and as appended bytes) and opt-in lossy ones (dropping light data,
dropping rarely visited chunks).

**Merging diff chains after a move between the parts.** A backup diffs a chunk or file
only against earlier versions in the same part, so a path whose history went back and
forth between the store itself and its private part (its rules changed) starts a new chain,
with a whole version, at every switch. `move-private`, `move-main` and `apply-private-rules`
move the stored versions as they are, so after a move those whole versions stay, as do the
ones `--leave-copies` stores whole. Rebuilding each moved path's versions as one jump-diff
chain would give that space back, but means decoding and diffing every version again
(slow for region files), and is rarely needed: an option on the moves, or a separate
command, if stores show it matters.

**Diffs across a moved path.** Minecraft 26.1 moved the overworld, Nether and End from
`region/`, `DIM-1/` and `DIM1/` (with their `entities/` and `poi/`) to
`dimensions/minecraft/<dimension>/`. Chunks are diffed only against the same region file's
earlier versions, so a world crossing 26.1 is stored whole once. Dimensions added by mods
were already under `dimensions/` (since 1.16) and do not move. Diffing against the old path
means recording a diff base's region file, not only its version: a store format change.
26.1 also moves other world data, which matters far less.

**Diffs across a format conversion.** Minecraft converts chunks to new formats (1.13's
block names, 1.18's taller worlds), and a converted chunk shares almost nothing byte-wise
with its old version, so it is stored whole. Converting the stored version the same way
before diffing would need Minecraft's own conversion.

**Mods that rewrite rebuildable caches.** Some mods keep large caches they can rebuild
(map mods' rendered tiles, for example), rewritten as play goes on and stored whole each
time. Leaving such folders out by default, mod by mod and after checking that each mod
rebuilds them, would save that space; to be collected as cases turn up.

## File metadata

Backups keep each file's bytes, permission bits and modification time, a Finder alias's
flag (aliases in the private part), empty folders, and symbolic links as links (store
format 12). Worth keeping, with care:

- **More extended attributes** (macOS, Linux) and **alternate data streams** (Windows). Most
  are noise or private (download quarantine flags and "where from" addresses, Windows' mark
  on a downloaded file), so only a list of useful ones: format 12 keeps attributes by name
  from such a list (`FileAttrs`), so adding one, such as Finder tags, needs no new format,
  only care with the cost (an alias is found by its first bytes, but tags could be on any
  file, and Java's view on macOS sees no `com.apple.` names, so each would be a call to
  `xattr`).
- **Ownership and access lists**, for servers restored as another user.

## Privacy

- **A report of paths whose names suggest secrets.** Names with `token`, `secret`,
  `password`, `credential`, `account` or `auth` in a backup, listed at backup time or by
  `info`, so people can add rules before sharing a store. A report rather than a rule:
  most such names are harmless (jars, key-binding configs), so it needs a careful list and
  a way to mark a path as checked, or it becomes noise people learn to ignore.

## Removing backups (pruning)

Never on by default. Removing chosen files from snapshots and deleting whole snapshots are
done: the command-line tool's `remove` and `delete` ([command line](command-line.md#removing-files-from-backups),
[how](java-engine.md#removing-files-and-deleting-snapshots)). Still to do:

- **Retention schedules** (keep hourly backups for a day, daily for a month, ...), opt-in,
  built on `delete`.
- **Rebasing**: where a deleted full version keeps its place holding the first version
  built on it, that version is stored whole; a later pass could turn it back into a diff
  of a kept neighbour where that is smaller (rarely: the version was full because its
  diff was large).
- **Deleting in parallel**: `remove` and `delete` go through chunks one at a time on one
  thread; rebuilding the versions built on deleted ones, diffing and verifying them is
  nearly all of their time, and chunks are independent. Workers (as many as `--threads`,
  the setting backups and restores use, which the mods pass from `backupThreads` and
  `restoreThreads`)
  could each compute a chunk's new rows, with one thread writing them, since the store
  has one writer; each chunk would stay one transaction. Same results, no extra space.

`remove`, `rewrite` and `delete` stay command-line only (decided 2026-10-12): they are the
most dangerous operations, so there is no mod command for them.

## Live chunk restores

A chunk restore closes the world (singleplayer: to the restore screen and back; a server
stops), puts the chunks into its region files and opens it again. Restoring them while the
world stays open was looked at before the first release and left for later, because:

- **Region files cannot be written from outside.** The game keeps them open and caches each
  one's table of where chunks are; what is written behind its back is lost or corrupts the
  file. The chunks would have to go through the game's own storage: from 1.14 the chunk
  map's I/O worker, on 1.12.2 and older the chunk loader and its region file cache, and
  from 1.17 also the separate entity storage, and the points-of-interest storage.
- **Loaded chunks.** A chunk in the range that is loaded (near a player, the spawn area,
  force-loaded, kept by a mod's chunk loader) must be dropped from memory without being
  saved, its entities removed, and read back; players near it only see it once it is sent
  to them again, and the neighbouring chunks' light must be recomputed.
- **Per-version code for every jar.** All of this is in the game's internals, which change
  between versions: about 40 jars over Fabric, NeoForge, Forge, legacy Forge and the
  Bukkit family (server internals, not the API), each needing its own in-game tests.

A first step could restore only ranges with no loaded chunk, through the game's storage,
on the Fabric and NeoForge jars from 1.18 on, and use the closed-world way everywhere
else. The closed-world way stays as the fallback in any case.

## Block-range backups and restores

Chunk-range backups and restores work on whole chunks: the corners are rounded out to
chunk borders (16-block steps), and the messages show the area that results. Restoring
an exact block box (a room, not the chunks around it) was looked at on 2026-10-14 and left
for after the first release. Chunks entirely inside the box would still go back whole;
only the chunks on its edges need merging, block by block, of the snapshot's chunk with
the live one:

- **Blocks.** 1.13 and later keep each 16x16x16 section as a palette plus packed indices
  (from 1.16 no index spans two longs), so a merge decodes both sections to 4096 states,
  takes the box's blocks from the snapshot, and re-encodes with a new palette and bit
  width. 1.12 and older keep byte arrays (`Blocks`, `Data`, `Add`), simpler to merge,
  though on 1.7.10 Forge numeric ids differ between worlds (the id check chunk restores
  already do). Sections the box crosses vertically need the world's height range
  (0-255 before 1.18, -64 to 319 since, more for some modded or data-pack worlds).
- **What sits on blocks.** Block entities (chests, signs, modded machines) and scheduled
  block ticks go by position; entities by position too, and from 1.17 they are in the
  separate `entities/` region files. Points of interest (`poi/`, 1.14+: beds, job sites,
  portals) would need the same merge.
- **What the game derives.** Light must be recomputed (drop the light arrays and mark the
  chunk unlit: `isLightOn` 0 from 1.14, `LightPopulated` 0 before), and heightmaps
  rebuilt or dropped. Biomes are per column before 1.18 and per 4x4x4 cell since: either
  keep the live ones or merge them too.
- **Modded data.** Mods keep their own per-chunk data (capabilities, attachments,
  extended block storage on 1.7.10), which cannot be split by block; the edge chunks
  would keep the live chunk's.

The engine already reads and writes chunk NBT for its diffs, so the merge is mostly new
section code per format, plus a test matrix over block formats and loaders. A backup of a
block box would store the edge chunks whole (the restore cuts the box out), so only
restores need the merge.

## Backup speed

- **The save without the disk flush on Spigot 1.16-1.17 and Paper before 1.19.4.** Their
  save without flush skips chunks whose save is not ready at once, and 1.16's wait for the
  writes always forces them (mod-architecture.md). One way that keeps their own full save:
  just before `save-all flush`, swap each open region file's `FileChannel` (one field of
  Minecraft's RegionFile, and the region file cache is one map) for a wrapper that passes
  everything on but skips `force()` while the backup's save runs. The server thread would
  still wait for the writes, but not for the force, which is most of that wait. Risks: it
  replaces a final field of live objects by reflection (allowed up to now, but newer Java
  warns, and may refuse, see JEP 500), region files opened during the save are still forced,
  and a wrapper that missed a method would break chunk writes, so it needs tests on each
  of those versions.

- **Temporary copies of what did not change**: each backup copies the world (and the game
  folder) to a temporary folder first, which reads and writes every file. Where the copy
  cannot be a clone (NTFS, ext4), that is a full copy every time. Since store format 12 the
  backup itself does not read again files unchanged in size and time (java-engine.md,
  "Files not read again"), and the validation after it still reads everything; copying
  only the changed files, and validating only them, would save the rest. Measured on a tester's hourly backups on Windows (a
  0.07-2 GiB world, 57 backups): a median backup took 21 s, of which the world copy took
  3 s (saving is paused only for that), the game folder copy and its snapshot 5 s, the
  world snapshot 6 s and validation 3 s, with 93% of chunks and 99% of game files
  unchanged. So it might save a third of a background backup and shorten the pause.

- **Chunks whose stored version is unrelated**: when Minecraft upgrades a world across a
  format change, or a region is regenerated, every changed chunk is still diffed against
  its previous version, and nearly all of those diffs are larger than the threshold and
  discarded. Such a snapshot backs up several times slower than a first backup of the
  same world. Most of the time goes into
  writing the whole diff and decoding both versions' block palettes. Diffs over the
  threshold are no longer replayed to verify them; a cheap check that skips the diff
  outright (sections whose palettes share no block states, a large DataVersion change)
  could remove the rest, but it changes which chunks get diffs, so it needs measuring
  on more series first.

## Memory

- **Manifests region by region.** A backup holds the previous snapshot's list of chunks and
  the new one whole, at about 10 bytes a chunk (an 8.5 GB modded world: 23 MB each), so
  memory still grows with the world, if slowly: a world of 50 million chunks (some 250 GB
  of region files) would need about 1 GB for the lists alone. Reading and writing payloads
  one region at a time, in sorted order, would bound it whatever the world's size. The
  choice between a delta and a full payload would need a first pass to count sizes, older
  payloads are not sorted (they would be read whole once), and the restore, validation and
  editing paths read whole maps today.
- **Large data files compared whole.** A file such as a modded world's structure data is
  decoded into a tree to compare it with its previous version: a 22 MB file took about
  300 MB for the two versions. A streaming comparison, or storing files above a size whole
  (larger backups), would bound it.

## Upgrading

- **An upgrade path from the first release on.** Before the first public release, stores,
  settings and rule files from test builds need not carry over. After it, each change needs
  one: the store records its format (`STORE_FORMAT_VERSION`), and the engine reads every
  older format, but settings have no version, so a changed default reaches only new
  settings files (an existing one keeps the old value it wrote). Rule files are written only
  when missing: a new built-in rule applies anyway (the defaults come from the engine), but
  the copy of the defaults in an existing file's comments goes stale. A settings version
  with one-time migrations, a note in chat for what changed, and upgrade tests from each
  released jar (an old store, settings and rules, then the new jar) would cover it.

## Damaged stores

`recover` rebuilds a damaged store database from what still reads, and `verify --deep`
names what does not. Beyond that:

- **A page scan of the database** for rows the tables no longer lead to (rows under a
  damaged interior page; interior pages are about 1 in 100 or fewer, so most damage hits
  leaves, which `recover` already handles).
- **A salvage restore**: everything that still decodes, and for a damaged chunk or file the
  newest earlier version that does, each named in a report.
- **Payload and manifest damage**: a damaged base payload loses every delta built on it;
  keeping a second copy of base payloads, or a way to rebuild a chain from the next full
  version, would limit that.
- **The guide on keeping a copy of the store elsewhere** (another drive or computer), the
  only protection against losing the drive.

## Import

- **Recovering cut-off zips**: a zip copied while it was still being written (for example
  by rsync while a backup mod was writing it) has no central directory at its end, so
  `import` names it and skips it (`--skip-unreadable`). The members written before the
  cut are usually intact, each with its own local header and checksum, so most of such
  a world could be recovered by reading the local headers in order and keeping each
  member whose data and CRC check out. The snapshot would then be marked as partial
  (which files are missing is not knowable from the zip alone).

## In game

- **A progress bar of our own.** The bar is Minecraft's action bar (1.8+): the line above
  the hotbar, where recent chat lines can cover it, in one look and place, and absent
  before 1.8. A boss bar (1.9+) would sit at the top, uncovered, but is the same kind of
  thing: Minecraft's look, Minecraft's place, newer versions only. A bar drawn by the mod
  could go anywhere, look like anything and work on every version, but only on clients
  with the mod: singleplayer first (the client reads the progress from the integrated
  server in the same process), then dedicated servers through a packet per loader
  generation. The drawing differs across about six rendering generations from 1.5 to
  26.x; Bukkit and clients without the mod would keep the action bar.
- **Backups outside launcher folders by default.** A per-user folder (by platform) as the
  default store, so deleting a pack in a launcher never deletes its backups; for now the
  store stays in the game folder, with a note in chat and `backupStore` to move it.
- **A backup when a world closes or a server stops.** Backups now start only from commands
  and the schedule. One on exit would catch the last stretch of play, but it holds up
  closing the game or stopping the server (a world copy, at least), and a server stopped by
  its host may be killed before it ends.
- **Starting the server again after a restore that needs it stopped.** World restores on
  Bukkit and environment restores finish in a helper after the game or server exits; the
  player or host then starts it again. The helper could run a command the host sets (as
  a panel's or script's own restart), but should never start Java itself: servers run under
  scripts, panels and services that would lose track of it, and a game started by a
  launcher has a login token and files the launcher sets up and removes for each start.

## Testing

- **portablemc 5.** The client tests launch games with portablemc 4.4 (pinned below 5).
  Version 5.0 is a rewrite, shipped as a command-line binary with no Python interface yet,
  so `tools/harness/portablemc_run.py`'s fix for NeoForge 26.x installers (the `{ROOT}`
  variable) cannot carry over as it is, and the options and per-platform workarounds in
  `tools/harness/client.py` and `fetch.py` need checking against it. Move over when 4.4
  stops handling new versions or loaders, or once 5.x has settled: first a few client
  tests on each platform through the 5.x binary.
