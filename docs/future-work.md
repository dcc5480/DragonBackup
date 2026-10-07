# Future work

Planned or considered, not yet done.

## Platforms

- **Folia** (Paper's multithreaded fork, about 0.7% of Bukkit-family servers): the plugin
  does not declare Folia support, so Folia refuses to load it. Supporting it means
  replacing the main-thread scheduling with Folia's region and global schedulers and
  reworking how saving is paused while a backup copies the worlds.
- **Minecraft versions without a jar yet**: each Fabric jar covers a range in which the
  game calls it uses are unchanged and the tests pass at both ends (see `minecraft_range`
  in the CI matrix), and together they cover every release from 1.14.1 to 26.3; see
  [version coverage](versions.md) for the NeoForge, Forge and Bukkit jars. Forge 1.20.2
  and later would need a ForgeGradle build (ModDevGradle's Forge plugin stops at 1.20.1).

## Backup size

See [size-ideas.md](size-ideas.md): lossless improvements and opt-in lossy ones (dropping
light data, dropping rarely visited chunks).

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
