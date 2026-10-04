# Future work

Planned or considered, not yet done.

## Platforms

- **Folia** (Paper's multithreaded fork, about 0.7% of Bukkit-family servers): the plugin
  does not declare Folia support, so Folia refuses to load it. Supporting it means
  replacing the main-thread scheduling with Folia's region and global schedulers and
  reworking how saving is paused while a backup copies the worlds.
- **Minecraft versions without a jar yet**: each Fabric jar covers a range in which the
  game calls it uses are unchanged and the tests pass at both ends (see `minecraft_range`
  in the CI matrix). Still uncovered on Fabric: 1.17.x, 1.20.3-1.20.6, 1.21.2-1.21.10 and
  26.1-26.2. The server side already works on all of them with a neighbouring jar; what
  differs is singleplayer world handling (1.17, 1.20.3, 1.20.5, 26.1) and the operator
  check (1.21.2), so each needs a build target or calls that work across the range. Forge
  and NeoForge jars still declare one Minecraft version each.

## Backup size

See [size-ideas.md](size-ideas.md): lossless improvements and opt-in lossy ones (dropping
light data, dropping rarely visited chunks).
