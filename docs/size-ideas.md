# Further ways to shrink backups

Ideas that are not implemented yet, with what is known about their value. Lossless ideas
keep restores byte-exact; lossy ones would only ever be opt-in (like pruning, never on by
default) and need restore verification that ignores exactly what was dropped.

## Lossless

### Done in store format 13

Mod jars stored by entries: each entry once, new versions as diffs, in deflated groups, rebuilt
byte for byte: see [Jars](java-engine.md#jars) in java-engine.md.

### Done in store format 5

Chunks saved again with only `LastUpdate`/`InhabitedTime` changed, and oversized chunks
(`.mcc` files) stored as chunks: see [Region files and chunks](java-engine.md#region-files-and-chunks) in java-engine.md.

### Done in store format 8

Files other than region files are compressed, logs that only grew are stored as their
added bytes, logs renamed on a restart as the bytes added to the file they were, large
files' parts are compressed, and identical files are stored once: see "Store format 8" in
[java-engine.md](java-engine.md#files).

`latest.log` used to be left out by default. Minecraft already keeps every finished log:
on each start it compresses the previous `latest.log` into `logs/<date>-<n>.log.gz`,
which backups keep. Backing up the live log as well stored the same lines twice, once
uncompressed under a name whose contents are replaced on every start, and every backup
stored the whole file again. Since format 8 a backup stores only a log's added bytes,
compressed, so the live log now costs about what its `.gz` costs a session later, and it
holds what happened since the last start, which is often what someone restoring wants to
read. It is backed up by default now. Measured cost:

| Sample | Cost of keeping `latest.log` |
|---|---|
| A NeoForge 1.21.1 pack (418 mods), one real session replayed three times, a backup every 1 or 5 minutes | 153–197 KB per session (the session's log is 161 KB as gzip); `debug.log`, already kept, costs about 1.6 MB per session |
| The same pack's first environment backup (1.29 GB) | 131 KB |
| A Forge 1.7.10 pack's server, 150 sessions (the full log goes to `fml-server-latest.log`) | 0.27 MB in all, the size of its rotated `.gz` files |
| The same pack's client, 436 sessions | 20.6 MB in all (the size of its rotated `.gz` files) |
| A vanilla 1.14.1 client, 24 real sessions | 1.6 KB per session (median); 12 KB on average, most of it from two sessions full of errors (57 and 149 KB) |
| The same sessions with a small vanilla 1.14.1 world (4 snapshots), a backup at the end of each session | 1.5 KB more per backup, next to 335 KB for the world and 44 KB for the rest of the game folder |
| The longest session, a backup every 5 minutes, world unchanged | 0.7 KB more per backup (5.8 KB instead of 5.1 KB) |
| A lightly modded 1.21.11 client, 3 sessions | 42 KB per session |

Small worlds are where the log weighs most, and it stays a few percent of a backup, except
in a session that logs an error over and over, which adds about that session's log as gzip
once.

Leaving Forge's live logs (`fml-server-latest.log`, `fml-client-latest.log`, `debug.log`)
out by default would remove most of what remains of the log cost, but changes what an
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
  dictionary keeps verbatim pieces of its sources. A candidate
  trained in 2026-10 with generated modded 1.21.1 series added made held-out modded 1.21.1
  diffs about 5% smaller and the rest no smaller on average, so it was not added: the
  current dictionaries come from generated diffs and real play on older versions, and a
  real gain needs more real play on recent ones.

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
