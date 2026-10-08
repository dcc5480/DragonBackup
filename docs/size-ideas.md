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
