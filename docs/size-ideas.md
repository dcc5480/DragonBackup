# Further ways to shrink backups

Ideas that are not implemented yet, with what is known about their value. Lossless ideas
keep restores byte-exact; lossy ones would only ever be opt-in (like pruning, never on by
default) and need restore verification that ignores exactly what was dropped.

## Lossless

### Done in store format 5

Chunks saved again with only `LastUpdate`/`InhabitedTime` changed, and oversized chunks
(`.mcc` files) stored as chunks: see "Store format 5" in [java-engine.md](java-engine.md).

### Files other than chunks

Region files are stored chunk by chunk and NBT files as diffs, but every other file (logs,
configs, scripts, mod jars) is stored whole and uncompressed each time it changes, and two
paths with the same content are stored twice. Files of 64 MiB or more are the exception:
they are kept in content-addressed 8 MiB parts, so identical parts are stored once
([store format 6](java-engine.md#store-format-6)). In world stores this costs little (in
the import below, 104 MB of 6.9 GiB), but environment stores are made of such files. In
the environment store of the [six-year import](java-engine.md#six-years-of-a-modded-server):

- **Growing logs: 1.3 GiB.** Forge 1.7.10's `logs/fml-server-latest.log` grew to 48 MB and
  was stored whole in each of 46 snapshots; the rotated `fml-server-1.log` to `-3.log`
  repeated the same content under new names.
- **The same file under two paths: 0.33 GiB.** Mod jars kept in `mods/` and in a dated
  copy of the folder.
- **Uncompressed text.** Logs, configs and scripts compress 5-10x with zlib, which both
  engines already use.

Three changes, which would need a new store format in both engines:

1. Store each full version by its content hash, shared by every path and snapshot (as
   the large-file parts are), so a copied, renamed or rotated file costs nothing.
2. Compress full versions of files that compress well (zlib, as diffs are; NBT files are
   usually gzip already, and jars and archives are zips).
3. Store a file that only grew (logs) as the previous version plus the appended bytes.

Together these would have made the 1.6 GiB above a few tens of megabytes. Leaving Forge's
live logs (`fml-server-latest.log`, `fml-client-latest.log`, `debug.log`) out by default,
as `latest.log` already is, would remove most of the log cost without a format change,
but changes what an environment backup keeps.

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
