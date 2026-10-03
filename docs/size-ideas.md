# Further ways to shrink backups

Ideas that are not implemented yet, with what is known about their value. Lossless ideas
keep restores byte-exact; lossy ones would only ever be opt-in (like pruning, never on by
default) and need restore verification that ignores exactly what was dropped.

## Lossless

### Volatile chunk fields in a per-region table

`LastUpdate` (game time of the last save) changes every time a chunk is saved, and
`InhabitedTime` grows while players are near. A chunk whose only change is one of these
still costs a stored diff: about 9 bytes of diff plus about 45 bytes of database row
(primary key, index entry, content hash) and a changed manifest entry.

Measured with `store_v2` format 4 (2026-10-03):

| Series | Diffs that change only these fields | Share of incremental bytes |
|---|---|---|
| Flat 1.21.11, 3 snapshots (opened and closed, little play) | 4,235 of 5,284 | about 60% |
| Vanilla 1.14.1, 3 snapshots (active play) | 1,081 of 6,550 | about 9% |
| Generated 1.21.11 / 26.3, 8 snapshots (scripted building) | 42 of 399 / 31 of 341 | about 3% |

So it matters most for idle time: servers backed up hourly with chunks loaded but nobody
building (spawn chunks, AFK players, chunk loaders), where most backups would shrink to
almost nothing.

Sketch: hash and diff chunks with these two fields masked out, and store them per region
and snapshot as delta-coded arrays (zero for unchanged chunks, so they compress to a few
bytes), in a table like `region_timestamps`. A restore writes the values back into the
rebuilt NBT; both are fixed-width longs, so the result stays byte-exact. Needs a new store
format and the same change in both engines, chunk restore and `verify --deep`.

[MineCommit](https://github.com/HairlessVillager/minecommit) separates the same two fields
for the same reason.

### Oversized chunks (`.mcc` files) as chunks

A chunk too large for its region file lives in `region/c.<x>.<z>.mcc`. Backups store the
region entry exactly and the `.mcc` file as an ordinary file: unchanged ones are shared,
changed ones are stored whole (the content is already zlib-compressed). Diffing them like chunks would only pay off for a world with a huge chunk that changes
every backup (a giant storage room or farm in one chunk).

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
