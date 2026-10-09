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
added bytes, logs renamed on a restart as the bytes added to the file they were, large
files' parts are compressed, and identical files are stored once: see "Store format 8" in
[java-engine.md](java-engine.md#store-format-8). Leaving Forge's live logs
(`fml-server-latest.log`, `fml-client-latest.log`, `debug.log`) out by default, as
`latest.log` is, would remove what remains of the log cost, but changes what an
environment backup keeps.

### Not done yet

- **Large files changed in the middle,** such as a plugin's database: only the 8 MiB parts
  that changed are stored again. Smaller or content-defined parts (cut where a rolling
  hash says, so an insertion does not move every later boundary) would store less per
  change, at the cost of more keys. Formats with their own structure could be handled by
  it: an SQLite database changes in pages of a fixed size, so a page-level diff against
  the previous version would store only the changed pages.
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
