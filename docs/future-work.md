# Future work

Planned or considered, not yet done.

## First after the release

**Restoring from the world list.** A world that crashes the game as it opens cannot be
restored with a command in game; the [command line](command-line.md) does it
([steps](troubleshooting.md)). A button on the singleplayer world list could open a list of
the selected world's backups, with the choice to restore the game folder as well. The
restore itself is the one that runs now once a world is left; the work is one more screen
for each group of versions whose screens differ.

**Changing settings in the game.** The [settings](settings.md) are in a file, read when the game
starts. Two steps, in this order:

1. A command, such as `/dragonbackup settings [name] [value]`, would work on every version, on
   servers and on Bukkit. Alone, it lists the settings with their values, a page at a time
   (`settings 2` shows the second page, as in `list` and `help`). With a name it says what the
   setting does, and with a value it checks the value and saves it. Backups and restores look
   settings up as they start, so most changes would apply from the next one. The reply
   would name the few that need a restart, such as the folder backups are kept in. Changing a setting
   would need level 4, and those that could harm a server in the wrong hands (folders, who
   may use the commands, links that lead outside the world) the console or singleplayer.
   Players below level 4 would not see the values that are folders, which can name the
   computer's user.
2. A settings screen, opened by the Config button of NeoForge's and Forge's mod list and by Mod
   Menu on Fabric. It would be made from the same list of settings as the command. Screens
   differ between Minecraft versions, so this is the larger part of the work.

## Platforms

- **Folia** (Paper's multithreaded fork, about 0.7% of Bukkit-family servers): the plugin
  does not declare Folia support, so Folia refuses to load it. Supporting it means
  replacing the main-thread scheduling with Folia's region and global schedulers and
  reworking how saving is paused while a backup copies the worlds.
- **Minecraft versions without a jar yet**: Forge 1.9.4, 1.11.2 and 1.13.2-1.14.3, and
  NeoForge 1.20.2 (ModDevGradle cannot set up NeoForge 20.2); see
  [version coverage](versions.md).
- **A smaller mod jar.** SQLite's native libraries are 7.1 of the CLI's 8.1 MB (13
  platforms, about 0.55 MB each), and every mod jar carries them. Dropping rare platforms
  (FreeBSD, Linux arm and armv7, Windows x86, maybe musl) or offering per-platform jars
  would about halve it; no maintained pure-Java SQLite fits (MIT, Java 8).

## Backup size

See [size-ideas.md](size-ideas.md): lossless improvements (files other than chunks stored
by content, compressed, and as appended bytes) and opt-in lossy ones (dropping light data,
dropping rarely visited chunks).

**Jars inside jars.** Store format 13 stores a jar's entries once and diffs new versions
(java-engine.md, "Jars"), but a jar nested in a mod's jar (`META-INF/jarjar`) is one
entry to it: the libraries in it are diffed as whole files, not shared with the same library
elsewhere. Splitting them the same way should save more on packs that bundle many; not
measured yet.

**Jars stored before format 13.** They stay whole, and a jar's first new version after the
upgrade shares nothing with them. Splitting them when a store is upgraded would save that
once, at the cost of reading every stored jar.

**Merging diff chains after a move between the sections.** A backup diffs a chunk or file
only against earlier versions in the same section, so a path whose history went back and
forth between the store itself and its private section (its rules changed) starts a new chain,
with a whole version, at every switch. `move-private`, `move-main` and `apply-private-rules`
move the stored versions as they are, so after a move those whole versions stay, as do the
ones `--leave-copies` stores whole. Rebuilding each moved path's versions as one jump-diff
chain would give that space back, but means decoding and diffing every version again
(slow for region files), and is rarely needed: an option on the moves, or a separate
command, if stores show it matters.

**Other moved paths.** Region files Minecraft moved (26.1's vanilla dimensions, 1.16's mod
dimensions) go on with their old path's versions (store format 12, `_rows`; java-engine.md). The rest of what 26.1 moved is stored
again once: players' files (`playerdata/` to `players/data/`, with `advancements/` and
`stats/`) and `data/` (per dimension). Identical files of 4 KiB or more are stored once
wherever they are, so this costs only the small and the changed ones, a few KB to a few MB.
Diffing a moved file against its old path's version would take the same kind of pairing
by path. Two other moves could use `_rows` as they are:

- A mod renaming a dimension (its folder under `dimensions/<mod>/`) in an update. No table
  can list these; a backup could pair a region folder
  that disappeared with one that appeared in the same snapshot when their region files have
  the same names and the same content for most chunks (by the content hashes stored).
  Rare, and a wrong pair costs only time (diffs no smaller than whole chunks are stored
  whole), never correctness.
- Mod dimensions across 1.13. Forge 1.12 and earlier kept them as `DIM<number>/`, the
  number given by each mod's config (or the world's), and Forge 1.13-1.15 as
  `<namespace>/<name>/`, so no table maps one to the other. The same pairing by content
  would find them, or the game itself: the mods could record, at each backup, which
  dimension each folder holds (Forge 1.12's DimensionManager knows each number's dimension
  type; 1.13 and later give each dimension its registry name), and a later backup would
  pair the folders whose recorded dimensions match. Names from before and after a mod's
  1.13 port do not always match, so it would still need the content check. Little would
  come of it: such worlds hardly ever cross into 1.13 with their mods (most mods offered no
  conversion), and 1.13 rewrites every chunk anyway (next), so the diffs would be no
  smaller than whole chunks; the pairing would only keep each dimension's history under
  one stored region.

**Diffs across a format conversion.** Minecraft converts chunks to new formats (1.13's
block names, 1.18's taller worlds), and a converted chunk shares almost nothing byte-wise
with its old version, so it is stored whole. Converting the stored version the same way
before diffing would need Minecraft's own conversion. (1.13 also renamed mod dimensions'
folders, above; vanilla's own kept `DIM-1/` and `DIM1/` until 26.1.)

**`remove` across moved paths.** `remove --path` takes out the paths its patterns select,
as they are named in each snapshot. A region file Minecraft moved has another path from
the move on (its chunks stored under the old one, `_rows`), so `--path /region/` removes
the overworld up to 26.1 and leaves it from 26.1 on, and the reverse. Someone erasing a
dimension may not know it moved. `remove` could name the moved paths it left (from `_rows`:
"dimensions/minecraft/overworld/region/ goes on from region/; add it to remove both"), or
an option could follow moves both ways. One case frees less than it could: removing the
moved path deletes the versions only it named, but only when every snapshot newer than its
last one names the old path's stored region through nothing else; after an earlier
`remove --snapshots` took the moved path out of the newest snapshots only, the old path's
entries there do, and those versions stay (nothing is lost; the space is not freed) until
the old path is removed too. Following moves would settle that as well.

**A player's own data from servers.** Backups run where a world runs: on the game's own
server in singleplayer (the game folder backed up with the world), or on a dedicated server
(its folder). A player who only joins other people's servers (dedicated servers, Realms, or a
world another player opened to LAN; the LAN host is backed up as in singleplayer) gets no
backups of what their game keeps locally for them: map mods' maps of those servers (Xaero's World Map's region
zips under `xaero/world-map/Multiplayer_*`, JourneyMap's `journeymap/data/mp/`), waypoints,
settings, screenshots. A backup of the game folder alone, on a schedule while connected or as
the game closes, would cover them (the private section already takes what names a server).

**Mods that rewrite rebuildable caches.** Some mods keep large caches they can rebuild
(map mods' rendered tiles, for example), rewritten as play goes on and stored whole each
time. Leaving such folders out by default, mod by mod and after checking that each mod
rebuilds them, saves that space. Left out so far are one world map mod's rendered map
(checked in a client: it is drawn again from the world's region files), two distant terrain
mods' databases, and the pictures of the web map plugins ([list](what-is-backed-up.md)). A world restore leaves
that rendered map as it was drawn from the newer world, since it lives in the game folder (a
restore of the game folder drops it): deleting the restored world's cache folders after a
world restore would have it drawn again, but means changing another mod's files from ours,
and its folder names escape some characters of world names, so the match needs care. The
same mod keeps its maps of servers in region zips of its own (not the game's region files,
and on a client the only copy), kept and stored whole: how large they grow, how often they
are rewritten, and whether storing their contents decompressed is worth it are open. Its
older layout (`XaeroWorldMap/` in older versions) is not checked and is backed up whole.
Data that cannot be rebuilt but defeats diffs (already compressed, rewritten whole) could instead be stored
decompressed and diffed, where a mod's license allows reading its formats. Beyond cases
turning up, a broad survey: the most used mods (by downloads and by how many modpacks
include them), the folders and files each writes, how large they grow and how they
change, and whether each is rebuilt, from mod descriptions, source repositories where
open, and backups of test worlds played with each. Like the survey of other backup mods, the
reading could be split among several agents, each reviewing a share of the mods.

**Chunk diffs compressed in groups.** Each chunk's diff is compressed on its own (with the
shared [dictionary](java-engine.md#diff-dictionary)) and is often 100-300 bytes, so what the diffs
of one backup have in common is stored in each. Compressed together in groups of 16-64 KiB with
the same dictionary, they took 81-83% of their size in a world in active play, hour by hour, 75-97%
in small test worlds, and 16-24% where most changed chunks had only been saved again (measured
2026-12-29). Diffs are only part of a backup, beside new chunks, files and the snapshot's list: the
whole backups would have been about 8%, 5-8% and 69% smaller. Jar entries are kept in groups this way already. To settle: a restore of a few chunks
and the check of a chain would read whole groups, deleting a snapshot would write the groups it
shares again, and it is a new store format.

**Large databases that change a little at a time.** Plugins and mods that keep their data in a
database file (block logs, for example) can make it hundreds of megabytes. A file of 64 MiB or
more is stored in 8 MiB parts and only the parts that changed are stored again, but a database's
changes are spread over the file, so a few small ones can touch most parts. Parts the size of the
database's own pages (SQLite's are 4 KiB by default), or a diff of each changed part, would keep
little more than what changed.

**Chunk formats of mods that store chunks their own way.** Cubic Chunks (Minecraft
1.10-1.12.2) keeps worlds in `region2d/*.2dr` (32x32 columns) and `region3d/*.3dr`
(16x16x16 cubes of 16x16x16 blocks): a header of 4-byte entries (sector offset and count,
512-byte sectors, no timestamps), then per entry a 4-byte length and a gzip-compressed NBT
compound. The engine knows only `.mca`/`.mcr`, so these are plain files: restored exactly,
but each one changed is stored whole again, up to a few MiB for one changed cube (a few
blocks changed added about 19 MB where a vanilla world adds tens of KB). Handling them as
regions would touch every place that assumes 32x32 chunks, 4 KiB sectors, a timestamp
table and zlib (scanning, rebuilding, chunk-range restores, search, the store's keys).
Smaller: a file diff encoding for such containers, beside the append and shared-content
diffs, storing the header, each changed entry as an NBT diff against the same key in the
previous version, and any bytes between entries, and rebuilding the file byte for byte
(the gzip NBT files' exact reproduction already does the entries). That needs a store
format of its own. Other mods and plugins that change how chunks are stored (some in
formats of their own, some compressing region files differently) are to be looked at
in the survey of other backup mods, so their worlds back up well.

## Reading worlds

- **Online-only files** (a world or game folder in iCloud Drive, OneDrive or Google Drive
  with files kept in the cloud only): a backup reads a small sample of each unchanged file
  of 1 MiB or more (`_sample`, java-engine.md "Files not read again"), and on iCloud
  Drive and OneDrive reading any of a file downloads all of it, so a backup of a world whose
  region files went online-only downloads most of them again (seen 2026-11-19: 130 of 166;
  Google Drive for desktop, which reads only what is asked: 3). Such files could be told apart
  (macOS: the dataless flag, which `find -flags dataless` lists in one call; Windows: the
  recall-on-data-access attribute, in Java's raw `dos:attributes`) and trusted by size and
  time alone. The mods' copies before a backup now leave unchanged files out, but read the
  same sample to tell (java-engine.md "Copies of what did not change"), so this would apply
  to them too. A world being played is local; what goes online-only is what the game has
  not opened for a long time.

- **Files changed without a new modification time.** A file written through a memory map
  keeps its time on Windows (Applied Energistics 2's compass files on Minecraft 1.7.10-1.12.2
  are written so), and a backup trusts an unchanged size, time and sample. Today: every file
  is read in turn within 24 backups (the rolling read), and a file found changed with the
  same time is read by every backup after (`read_always`). So a file written so is missed
  until its first turn, and one changed that way and then again with a new time before its
  turn is never marked. Ways to close it: knowing the
  mods that write so (by folder), or reading the volume's change journal (NTFS's USN
  journal, which should record such writes, to be checked, but needs administrator rights).

## File metadata

Backups keep each file's bytes, permission bits and modification time, a Finder alias's
flag (aliases in the private section), empty folders, and symbolic links as links (store
format 12). Worth keeping, with care:

- **More extended attributes** (macOS, Linux) and **alternate data streams** (Windows). Most
  are noise or private (download quarantine flags and "where from" addresses, Windows' mark
  on a downloaded file), so only a list of useful ones: format 12 keeps attributes by name
  from such a list (`FileAttrs`), so adding one, such as Finder tags, needs no new format,
  only care with the cost (an alias is found by its first bytes, but tags could be on any
  file, and Java's view on macOS sees no `com.apple.` names, so each would be a call to
  `xattr`).
- **Names in another Unicode form**: Dropbox on macOS renames files and folders to NFD
  (decomposed accents) seconds after they are written, and macOS treats both forms as the
  same name, so a backup after such a rename stores the file again under its new name, and
  a restore on Linux, where the forms are different names, gives the NFD one. Matching names
  across snapshots by their NFC form (as restores already compare names on disks that ignore
  case) would store nothing again. Rare in worlds, whose names are ASCII but for what players
  name things (a datapack, a structure file).
- **Ownership and access lists**, for servers restored as another user. Rarely needed: a
  restore's files belong to whoever restores, which is what a server run by that user needs,
  and restoring others' ownership takes root (Linux, macOS) or an administrator (Windows).

## Privacy

- **Encrypted backups.** Backups are not encrypted: whoever can read the backup folder can
  read what is in it. Encryption would help most for a mirror in a synced folder or on a drive
  you carry around. The store itself is next to the world, which is not encrypted either, so
  encrypting only the mirror may be enough. Each stored version of a chunk or file would be
  encrypted on its own, after it is hashed and compressed: a backup then encrypts only what it
  adds, a restore decrypts only what it needs, and damage stays in one version and the diffs
  built on it. The names, sizes and hashes in the database say a lot about the contents, so
  they need encrypting too. A second hash, of the encrypted bytes, would let a mirror be
  checked without the password. To settle: how to encrypt the lists; where the password is kept
  so that scheduled backups can run without asking for it; that a lost password means lost
  backups; and the space it takes (about 30 bytes a version, next to diffs of a few hundred).
  Java's own ciphers should be used, not our own. Until then, an encrypted drive or a sync
  service that encrypts the files can do this.
- **A report of paths whose names suggest secrets.** Names with `token`, `secret`,
  `password`, `credential`, `account` or `auth` in a backup, listed at backup time or by
  `info`, so people can add rules before sharing a store. A report rather than a rule:
  most such names are harmless (jars, key-binding configs), so it needs a careful list and
  a way to mark a path as checked, or it becomes noise people learn to ignore.

## Removing backups (pruning)

Never on by default. Removing chosen files from snapshots and deleting whole snapshots are
done: the command-line tool's `remove` and `delete` ([command line](command-line.md#removing-files-from-backups),
[how](java-engine.md#removing-files-and-deleting-snapshots)). Still to do:

- **Retention schedules**, opt-in, built on `delete`. The settings would follow the convention of other
  backup programs: how many of the newest hourly, daily, weekly, monthly and yearly backups to keep,
  each counting only the hours, days and so on that have a backup, so that a world nobody plays
  loses nothing. A suggested schedule: hourly for a day, daily for a month, monthly without limit.
  Only scheduled backups would be deleted: manual ones, those with a note and those made before
  a restore stay. To keep it cheap, it would run once a day for everything due, since a delete reads
  the whole store's lists however few snapshots go, and leave out the compaction: later
  backups use the freed space. It should show what it would delete before it is turned on.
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

- **Finishing an edit cut short from the commands that only read.** Today the next backup or
  edit finishes it, and `list`, `restore`, `verify`, `validate` and the like only say it was
  cut short, as they run without the write lock (so alongside a backup), on stores they must
  not change (a mirror, read-only media), and at times that may be urgent (a restore). Those
  that run long anyway (`restore`, `verify`, `validate`) could finish it first when they can
  take the write lock on a writable store that is not a mirror, or behind an option. An erase
  of one snapshot or path on a 2.8 GB store of 40 snapshots took 13 to 23 seconds (deleting 37
  of them at once, two minutes).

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

- **Checking for Finder aliases on more threads.** On macOS, a backup first reads the start
  of each small file the rules keep in the main section, to find Finder aliases for the
  private section (`SnapshotCreator.aliases`), on one thread and before it reports any
  progress: about 4 s for 30,000 small files on an Apple M3 Pro, longer on a hard disk. It
  could read them on the backup's threads, or only the files whose size and time changed
  since the snapshot before (an alias found then is still one).

- **Faster compression of our own.** Recompressing jars (the mods' default since store
  format 13) trades restore time for space: a large modpack's game folder takes about 15%
  less room (1,305 MB to 1,131 MB over eight releases), but restoring its jars takes 18-24 s
  instead of 2.5-5.6 s, because each entry held decompressed is deflated again by the
  engine's pure-Java port of zlib, 1.2-1.3 times as slow as Java's zlib (tools/zlib_speed.py),
  where a backup's own deflating is about 95% of its CPU time. Ideas: rebuild entries with
  Java's zlib where it writes standard zlib's bytes (the rebuilt jar is checked against its
  hash anyway, so a mismatch could fall back to the port); speed up the port's hot paths
  (longest_match and deflate_slow, over half its time); rebuild a jar's entries on more
  threads; a faster codec for group data (zstd measured: about 4% smaller than Deflate 6
  and several times faster, but the pure-Java library uses sun.misc.Unsafe and adds a
  dependency). `recompress-jars --undo` and `recompressJars` false give the restore speed
  back now, at the cost of the space.

- **Files written during the world copy**: the game's own saves are paused and flushed
  before the copy, but a mod that writes on its own thread is not, and nothing detects a
  file that changed while it was copied. Comparing each file's size and time with its
  copy afterwards, and copying again any that changed, would catch that without admin
  rights (it cannot make related files, such as a database and its `-wal`, match each
  other; only a filesystem snapshot can). Not added: 10 backups of a modded server
  generating chunks, its copies on another volume so that none could clone, showed no
  file written during a copy and no damaged chunk. Those copies took at most 1.4 s, so
  this is worth measuring again on a multi-GB world, where a copy takes minutes.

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

- **Saving before a backup without waiting for chunk generation**: the save before a
  backup is Minecraft's full save without the disk flush. It serializes changed chunks on
  the server thread, and also waits for every loaded chunk still being generated. On a
  world created seconds before (1.20.1, generating its view area) that held the server for
  13 s; a scheduled backup's save on the same game took 0.2 s. Minecraft's lighter save
  (the autosave's) skips chunks saved in the last 10 s (1.18+), so it can miss changes. A
  save of every finished chunk that does not wait for generation would need a mixin per
  version; uncommon (exploring, pregenerating, new worlds), so not done.

- **Exact chunk compression on any machine**: chunk content is always restored exactly, and
  chunks stored whole byte for byte, but a chunk rebuilt from a diff is compressed again,
  matching its old bytes only if the restoring zlib behaves like the one that wrote it.
  The engine keeps Java's zlib where it writes standard zlib's bytes and otherwise uses its
  own port (`ExactDeflate`, 1.2-1.3 times as slow). Where the port does not reproduce chunks but
  the JVM's own zlib does (its game wrote them), diffs record that and restores use the
  JVM's zlib. Left: a world restored on another machine than the one whose zlib wrote it
  (zlib-ng there, standard zlib here, or the reverse), or written by a third library,
  gets equally valid but other bytes. Options: always the port for chunks (same bytes
  everywhere, slower restores), or record which zlib wrote a world.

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
  format from 9 on (`OLDEST_FORMAT`; older test-build stores are refused), but settings have no version, so a changed default reaches only new
  settings files (an existing one keeps the old value it wrote). Rule files are written only
  when missing: a new built-in rule applies anyway (the defaults come from the engine), but
  the copy of the defaults in an existing file's comments goes stale. A settings version
  with one-time migrations, a note in chat for what changed, and upgrade tests from each
  released jar (an old store, settings and rules, then the new jar) would cover it.
- **Removing the support for test builds' names.** Builds before the first release called the game
  folder the "environment", also in a folder, two rule files and two settings, which are
  renamed when they are found (about 60 lines: `PrivateData.gameFolders`, `isGameFolders` and
  `renamed`, `BackupProcess.defaultEnvironmentStorePath`, `DragonBackupConfig.renameSettings` and
  `renamePolicyFile`). No released version needs this, so it can be deleted once nobody uses
  stores from those builds.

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

## Mirrors

`mirrorFolders` and `backup --mirror` keep a second, complete copy of each store elsewhere,
brought up to date after each backup (guide.md "Mirrors", java-engine.md). Beyond that:

- **Automatic checks and repairs outside the game.** The rolling check of the store and its
  repairs run after backups made in the game. Backups made with the command-line tool, from a
  scheduled job for example, are checked only when `verify` is run, and nothing is repaired. An
  option of `backup` could do both.
- **Repairing the store from its mirror on the command line.** The rolling check (`mirrorCheckEvery`) repairs the
  mirror from the store, copying only what passes its check, and reports damage found in the
  store, which the mirror keeps a sound copy of. In game, the store's own check then
  puts that copy back (java-engine.md, "Damage in the store"); on the command line, and when the
  database no longer opens, that is by hand (restore from the mirror, or use it as the store). A `recover --from-mirror` that
  copies into the store the rows and files that fail there and pass in the mirror, under the
  store's write lock, would close that. Top-level manifests have no checksum: a damaged note
  or time that still parses is found (it differs from the other copy) but neither side can
  be chosen; a hash of each manifest would settle it.
- **Mirrors on their own schedule**: synced less often than backups (daily to a slow
  share), or only when the drive is connected, not at every backup.
- **The private section left out** of a mirror in a synced folder, so player data and logs
  stay off the cloud (today the mirror holds the private section and the logs, as the store
  does).
- **A store that remembers its mirror folders.** An edit on the command line syncs the
  mirrors given with `--mirror` and those the store's game settings list (`GameMirrors`),
  which covers stores the mods keep. A store backed up only from the command line has no
  settings: an edit that forgets `--mirror` leaves its mirrors behind until the next backup
  with `--mirror`. The store could list the folders its last syncs used (a `store_meta`
  entry, no format change) and an edit sync them too. Against: hidden state that travels
  with a copied store (a copy would sync the original's mirrors, or be refused by them), and
  a folder that moved or a drive that is gone would need clearing by hand. A lighter step:
  an edit warns that the mirrors last synced were not brought up to date.
- **Logs and the copy index in a mirror, checked by a hash.** A sync copies a log only added
  to by the bytes added, and any other change whole: the copy index is rewritten at every
  backup, and without a hash a sync cannot tell that from damage to the store's copy, which
  it would then copy over a sound one. The check compares them once per pass and keeps the
  copy that reads (`compareLocal`), so this matters only for damage that still reads and
  reaches the next sync first. Neither file is needed to restore (the copy index is rebuilt
  by reading everything, the logs are for troubleshooting), so this is a low priority; a
  hash written beside each when the store writes it would settle it.
- **A store written from two computers**: a mirror is written only by its store's syncs
  (a mirror backed up into becomes a store of its own, which its store's syncs then refuse);
  two computers backing up into one store, each syncing its own mirrors, is unsupported.

## Import

- **More from the file a zip was cut in.** A partial snapshot (java-engine.md) keeps what
  was read of it as `.dragonbackup-partial/<path>`, and of a region file its whole chunks.
  An NBT file cut short (a `level.dat`, a player file) could give back its tags up to the
  cut, and the region file's chunk at the cut what of it decompresses; neither is worth
  it until someone needs it.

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
  Bukkit and game folder restores finish in a helper after the game or server exits; the
  player or host then starts it again. The helper could run a command the host sets (as
  a panel's or script's own restart), but should never start Java itself: servers run under
  scripts, panels and services that would lose track of it, and a game started by a
  launcher has a login token and files the launcher sets up and removes for each start.

## Stores in synced folders

guide.md advises against a store in a cloud-synced folder. A simulation
(tests/ci/test_synced_store.py; no real sync tool) shows what a second computer sees: a
sync tool copies each file on its own, so the database can be from one moment and the
snapshot files from another. That much is safe: a snapshot whose rows have not arrived
fails `verify` and its restore, and one whose files have not arrived is not listed. Beyond
that:

- **Snapshot files from another copy of the store.** When two computers both back up into
  their copies of one store and the sync tool merges them, it keeps one computer's
  `store.db` (the other's becomes a conflict copy, which the engine ignores) and every
  snapshot file of both, since the time in their names differs: two `<time>_N.json` files
  for the same snapshot N. `BackupStore.manifestFiles` keeps whichever the folder lists
  last, which depends on the filesystem, and the payload names versions, not hashes, so
  nothing ties a snapshot file to the database that wrote it. With the other computer's
  database, `verify --deep` passes and the restore mixes the two worlds without a word.
  The computer whose database was lost cannot have its snapshot back anyway, but the one
  kept can be read through the other's file too, so even the surviving backup restores
  wrong. The test keeps this as an expected failure (it passes only when the folder order happens to suit both of its merges). The fix: the database records each
  snapshot's file name when it is written (a `store_meta` key per snapshot, or a table: a
  format change), the engine reads only the file its database wrote and names the others
  ("from another copy of this store: a sync conflict?"), and a snapshot two files claim
  with no record (made before the fix) is refused rather than guessed. Every writer of
  snapshot files needs it: backups, cut-off partials, the private section, section moves,
  edits, mirrors, `recover`, imports. A cheaper first step: refuse any snapshot number two
  files claim, which turns the silent mix into a refusal.
- **A database and a journal from different moments.** While a store is open, SQLite keeps
  its latest commits in `store.db-wal`, and SQLite does not check that a WAL belongs to the
  database beside it: a reader replays any WAL whose own checksums hold. A copy that brings
  a newer `store.db` but leaves an older `store.db-wal` in place (a sync tool, or `rsync`
  without `--delete`, after the source's WAL was removed) hands the new database the old
  pages: on a 4.7 GB store (2026-11-28, an APFS clone) `quick_check` then failed and the
  closing checkpoint cut the database back to the WAL's older size, losing every page
  written since. A store is only safe to copy closed (no WAL), or with `store.db` and its
  WAL taken at the same moment; a mirror (`mirrorFolders`) copies it safely while open.
  (SQLite removes the WAL when the last connection closes, so only a copy taken while the
  store was open carries one.) A possible guard: the engine records in a file beside the
  database which WAL (its salts) goes with it, and a store opened with any other is
  refused and the WAL set aside, rather than replayed.
- **A run with real sync tools on two computers** (OneDrive, iCloud Drive, Google Drive,
  Dropbox): what each names its conflict copies (the simulation uses Dropbox's style), in
  what order it uploads a backup's files, and whether one renames or locks a file while
  the other computer reads the store.

## Testing

- **portablemc 5.** The client tests launch games with portablemc 4.4 (pinned below 5).
  Version 5.0 is a rewrite, shipped as a command-line binary with no Python interface yet,
  so `tools/harness/portablemc_run.py`'s fix for NeoForge 26.x installers (the `{ROOT}`
  variable) cannot carry over as it is, and the options and per-platform workarounds in
  `tools/harness/client.py` and `fetch.py` need checking against it. Move over when 4.4
  stops handling new versions or loaders, or once 5.x has settled: first a few client
  tests on each platform through the 5.x binary.
- **World-edit rounds in the soak.** The soak's extreme rounds change worlds with vanilla
  commands (huge `/fill` and `/clone`, structures, TNT, fast random ticks, new areas). A
  world-edit mod's commands (setting, copying and pasting regions far larger than `/fill`
  allows, smoothing terrain, regenerating chunks) would add changes of a size and shape the
  game's commands cannot make, on a soak server that runs that mod.
- **The tester's helper on Windows 11 and ARM.** `tools/tester/dragonbackup-test.ps1`, the
  script testers run once to report their setup and time a few backups, ran on Windows 10
  with PowerShell 5.1. Windows 11 comes with the same PowerShell, so it should run there as
  it is; a run on Windows 11, and on an ARM PC, would confirm it.
