# Future work

Planned or considered, not yet done.

## Platforms

- **Folia** (Paper's multithreaded fork, about 0.7% of Bukkit-family servers): the plugin
  does not declare Folia support, so Folia refuses to load it. Supporting it means
  replacing the main-thread scheduling with Folia's region and global schedulers and
  reworking how saving is paused while a backup copies the worlds.
- **Minecraft versions without a jar yet**: each Fabric jar covers a range in which the
  game calls it uses are unchanged and the tests pass at both ends (see `minecraft_range`
  in the CI matrix), and together they cover every release from 1.14.1 to 26.3 except
  1.17 (1.17.1 is covered): on 1.17 a world save with flush never finishes, inside
  Minecraft's entity storage, so backups time out. Forge and NeoForge jars still declare
  one Minecraft version each.

## Backup size

See [size-ideas.md](size-ideas.md): lossless improvements and opt-in lossy ones (dropping
light data, dropping rarely visited chunks).
