# Further ways to shrink backups

Ideas that are not implemented yet, with what is known about their value. Lossless ideas
keep restores byte-exact; lossy ones would only ever be opt-in (like pruning, never on by
default) and need restore verification that ignores exactly what was dropped.

## Lossless

### Done in store format 5

Chunks saved again with only `LastUpdate`/`InhabitedTime` changed, and oversized chunks
(`.mcc` files) stored as chunks: see "Store format 5" in [java-engine.md](java-engine.md).

### Done in store format 8

Files other than region files are compressed, logs that only grew are stored as their
added bytes, and identical files are stored once: see "Store format 8" in
[java-engine.md](java-engine.md#store-format-8). Large files (64 MiB or more, stored in
parts) are not compressed yet. Leaving Forge's live logs (`fml-server-latest.log`,
`fml-client-latest.log`, `debug.log`) out by default, as `latest.log` is, would remove
what remains of the log cost, but changes what an environment backup keeps.

### Not done yet

Measured on the server-folder series (45 snapshots of a modded 1.7.10 server, 383 MB in
format 8, 19 MB of it added by the 44 later snapshots):

- **Logs that grow past 64 MiB.** From 64 MiB a file is stored in 8 MiB parts and is never
  held in memory whole, so it gets no append diffs. A growing log then shares its full
  parts and stores its last, changed part again, uncompressed: about 4 MiB per backup
  instead of tens of KB. This series' live log reached 48 MB, so a longer-running server
  would cross the limit. Two changes would bring the cost back near an append diff's:
  compressing each part (its key stays the hash of its raw bytes, so sharing parts is
  unaffected), and splitting what follows the last full 8 MiB part into 1 MiB parts, so
  growth changes only the last small one. Readers already join parts of any size, so the
  second change needs no format change. Deciding by compressed size instead (keeping a
  file that compresses below the limit as one row) would need restores and diff bases to
  stream such files, in both engines.
- **Rotated logs.** On a restart the live log is renamed, and the new copy is the last
  backed-up version plus the lines written since. That version is an append diff, and
  shared content only refers to full versions, so the renamed log is stored again,
  compressed: 0.9 MB and 3.1 MB for two of this series' three restarts. That is about a
  fifth of what the 44 later snapshots add. Logs renamed again later (`-1` to `-2`) are
  exact copies of full versions and are already shared. An append diff based on another
  path's version (the files that changed in the same folder are the candidates) would
  store the renamed log in 0–400 KB. Diff chains would then cross paths, which restores,
  verification and pruning would all have to follow.
- **Preset dictionaries.** Compressing an append diff with the base's last 32 KiB as its
  dictionary saved 0.4% (47 MB of appended log lines: 2,821 KB against 2,810 KB). Deflate's
  32 KiB window already covers it after the first few lines. A dictionary for small text
  files saved 4% of the configs' compressed size (about 40 KB here), and mods' configs
  differ too much for a built-in one to do much better. A new chunk-diff dictionary would
  be the third: the second was built in store format 4, and leave-one-out measurements
  found that a dictionary built from a store's own diffs does no better than the shared
  one (see [Diff dictionary](java-engine.md#diff-dictionary)). Any dictionary would be
  built only from generated test worlds and servers and the project's own worlds: a
  dictionary keeps verbatim pieces of its sources.

## Lossy (opt-in only)

### Dropping light data

Block and sky light (`BlockLight`, `SkyLight`) are 2 KB per section before compression
and can be recomputed. MineCommit drops them and sets `isLightOn` to false so the game
relights the chunk on load. Caveats: only 1.14+ relights on that flag (older versions
would keep wrong light until blocks change), relighting large areas costs server time
after a restore, and mods with custom light may not relight the same way.

### Dropping rarely visited chunks

Chunks players barely visited (low `InhabitedTime`, as Chronos Backups and MCA Selector
offer) or that never finished generating (`Status` not full) can be regenerated from the
seed. Caveats: the regenerated chunks match only if the generator and its mods are
unchanged, structures and features cross chunk borders, and a chunk the player built in
briefly can still have low `InhabitedTime`. This belongs with pruning: a per-snapshot or
per-store setting, off by default, clearly reported in the snapshot list.
