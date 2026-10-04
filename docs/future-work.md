# Future work

Planned or considered, not yet done.

## Platforms

- **Folia** (Paper's multithreaded fork, about 0.7% of Bukkit-family servers): the plugin
  does not declare Folia support, so Folia refuses to load it. Supporting it means
  replacing the main-thread scheduling with Folia's region and global schedulers and
  reworking how saving is paused while a backup copies the worlds.
- **Minecraft versions between the targets**: each jar declares exactly the Minecraft
  version it was built for, so for example 1.20.4, 1.21.4 or Fabric 1.19.2 have no jar
  yet. Each needs its own build target, or a range on an existing jar once the server and
  singleplayer tests pass on every version in it.

## Backup size

See [size-ideas.md](size-ideas.md): lossless improvements and opt-in lossy ones (dropping
light data, dropping rarely visited chunks).
