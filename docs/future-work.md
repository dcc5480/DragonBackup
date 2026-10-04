# Future work

Planned or considered, not yet done.

## Platforms

- **Folia** (Paper's multithreaded fork, about 0.7% of Bukkit-family servers): the plugin
  does not declare Folia support, so Folia refuses to load it. Supporting it means
  replacing the main-thread scheduling with Folia's region and global schedulers and
  reworking how saving is paused while a backup copies the worlds.
- **Spigot**: the plugin uses only the Bukkit API and should work; automated tests run
  on Paper and Purpur.
- **More Forge versions**: 1.16.5 and 1.18.2 (by CurseForge modpack downloads, the most
  used versions not covered yet).

## Backup size

See [size-ideas.md](size-ideas.md): lossless improvements and opt-in lossy ones (dropping
light data, dropping rarely visited chunks).
