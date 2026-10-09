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

## Permissions

- **Worlds opened to LAN**: in singleplayer `/dragonbackup` needs no cheats, but the check
  (`DragonBackupCommands.canUse`) allows every player of the integrated server, so guests
  on a world opened to LAN can use it too, restores included. Once the world is opened
  to LAN it should need operator permission (or be limited to the host). Each loader
  adapter needs a version-specific "is published" (or "is the host") call for that.

## Backup size

See [size-ideas.md](size-ideas.md): lossless improvements (files other than chunks stored
by content, compressed, and as appended bytes) and opt-in lossy ones (dropping light data,
dropping rarely visited chunks).

## Removing backups (pruning)

Never on by default. Two operations, both in the command-line tool first:

1. **Forget paths**: remove files matching a pattern from every snapshot (or chosen ones),
   for the case that matters most: something backed up by mistake, such as a world zip
   left in the server folder. The manifests' entries for those paths are removed, then
   their rows (and their parts, once no file uses them) are deleted.
2. **Delete snapshots**: remove chosen snapshots, then delete every stored version that no
   remaining snapshot needs. A version still needed as the base of a kept diff stays,
   so deleting snapshots between kept ones frees little unless the kept diffs are rebuilt
   against kept bases (rebased), which costs a restore and a backup of each.

A file version may also hold the content that versions of other paths or snapshots refer
to (store format 8, [shared content](java-engine.md#store-format-8)): before deleting it,
the versions referring to it are found through the content-hash index, and it is kept or
its data moved to one of them. A version can also be the base of an append diff of another
file in its folder (a renamed log, tag `0x04`): those are found among that folder's diffs,
and are rebuilt as full versions (or rebased) before the base goes. If that lookup needs to
be fast, a column naming the base's path, indexed for such rows, would do it.

Both write the new manifests first (a delta payload whose base goes is rewritten as a
full one) and delete rows after, so an interruption leaves only unreferenced rows, which
the next run removes. A dry run reports what would be freed. SQLite reuses the freed pages;
shrinking the file needs `VACUUM`, which rewrites the whole store and needs as much free
space, so it would be a separate, explicit step. Retention schedules (keep hourly backups
for a day, daily for a month, ...) could follow, also opt-in.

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
