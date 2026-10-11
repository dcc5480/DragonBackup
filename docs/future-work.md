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

## Removing backups (pruning)

Never on by default. Removing chosen files from snapshots is done: the command-line tool's
`remove` ([command line](command-line.md#removing-files-from-backups),
[how](java-engine.md#removing-files)). Still to do:

- **Delete snapshots**: remove chosen snapshots, then delete every stored version no
  remaining snapshot names, with the same machinery as `remove` (payloads rewritten under
  new names before the manifests change, what is built on a deleted version stored whole
  first, secure delete). A version that is the base of a kept diff is stored whole in that
  diff's place, so deleting snapshots between kept ones frees space only where the kept
  versions are not themselves diffs of the deleted ones; rebuilding the kept diffs against
  kept bases (rebasing) would free more.
- **A mod command** for `remove`, `rewrite` and deleting snapshots, run like a restore
  (with a confirmation, and the store's write lock against a backup).
- **Retention schedules** (keep hourly backups for a day, daily for a month, ...), opt-in.

## Live chunk restores

A chunk restore closes the world (singleplayer: to the title screen and back; a server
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

## Backup speed

- **Chunks whose stored version is unrelated**: when Minecraft upgrades a world across a
  format change, or a region is regenerated, every changed chunk is still diffed against
  its previous version, and nearly all of those diffs are larger than the threshold and
  discarded. Such a snapshot backs up several times slower than a first backup of the
  same world. Most of the time goes into
  writing the whole diff and decoding both versions' block palettes. Diffs over the
  threshold are no longer replayed to verify them; a cheap check that skips the diff
  outright (sections whose palettes share no block states, a large DataVersion change)
  could remove the rest, but it changes which chunks get diffs, so it needs measuring
  on real series first.

## Import

- **Recovering cut-off zips**: a zip copied while it was still being written (for example
  by rsync while a backup mod was writing it) has no central directory at its end, so
  `import` names it and skips it (`--skip-unreadable`). The members written before the
  cut are usually intact, each with its own local header and checksum, so most of such
  a world could be recovered by reading the local headers in order and keeping each
  member whose data and CRC check out. The snapshot would then be marked as partial
  (which files are missing is not knowable from the zip alone).
