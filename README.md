# Dragon Backup

Backups for Minecraft Java Edition worlds that keep everything and take almost no space.
Each backup stores only the chunks and files that changed since the one before, mostly as
small diffs, and every backup restores the world exactly, byte for byte.

For example, six and a half years of a modded 1.7.10 server, 431 copies of an 8.5 GiB
world (2,380 GiB in all), fit in a 6.9 GiB store; an hourly backup of it takes 13 seconds
and adds about 450 KiB ([details](docs/java-engine.md#six-years-of-a-modded-server)).

## Features

- **Backups while you play.** Saving pauses for a moment while the world is copied; the
  game carries on during the backup. Every hour of play by default (time a paused or
  stopped game is not counted), or on demand with `/dragonbackup start`.
- **Checked restores.** Every backup is compared with the world before it counts as done.
  Restores put back a whole world, only the mods and configs (the "environment"), a
  rectangle of chunks, or single files, and always back up the current world first.
- **Mods and configs too.** The game or server folder is backed up next to the world,
  without the worlds in it.
- **Every Minecraft world format** from Alpha to 26.x, modded worlds included.
- **Mods for Fabric, NeoForge and Forge, and a plugin for Bukkit** (Spigot, Paper):
  Fabric 1.14.1-26.3 (every release), NeoForge 1.20.3-26.3, Forge 1.5.2-26.3 (most
  releases), Bukkit 1.8.8 and later ([version coverage](docs/versions.md)).
- **No other software.** The backup engine is inside the jar and runs on the game's own
  Java. The same jar is a command-line tool for working with backups without the game,
  and for importing backups made with other tools.

## Getting started

1. Download the jar for your loader and Minecraft version ([which jar](docs/install.md#which-jar))
   and put it in `mods/` (Bukkit: `plugins/`). Fabric also needs Fabric API.
2. Start the game or server, open a world, and run `/dragonbackup start`.
3. `/dragonbackup list` shows your backups; `/dragonbackup restore help` explains restores.

Backups are kept in `dragon_backups/` in the game or server folder.

## Documentation

For players and server operators:

- [Installing](docs/install.md): jars, installation, settings and troubleshooting
- [Using Dragon Backup](docs/guide.md): backing up, scheduling, restoring, what is kept
- [Files and folders](docs/files.md): where settings, rules, backups and logs are kept
- [The command-line tool](docs/command-line.md): restoring files, checking stores,
  importing old backups
- [Version coverage](docs/versions.md)

For developers:

- [Building](docs/building.md) and [testing](docs/testing.md)
- [Mod architecture](docs/mod-architecture.md) and [how the mods run the engine](docs/mod-interface.md)
- [The engine](docs/java-engine.md): store formats, speed;
  [chunk diffs](docs/chunk_diff.md); [validation](docs/validation.md)
- [Future work](docs/future-work.md) and [ideas for smaller backups](docs/size-ideas.md)

## Repository

```
core/            the backup engine and command-line tool (Java 8+), embedded in every jar
mod-common/      what every mod and the plugin does (backups, restores, commands, schedule)
fabric-mod/      Fabric
neoforge-mod/    NeoForge
forge-*/         Forge: forge-modern (1.17.1-1.20.1) and the builds of its code for
                 1.14.4-1.16.5, 1.20.2-1.21.10 and 1.21.11-26.x; forge-mod (1.7.10),
                 forge-1122 (1.12.2) and its 1.10.2/1.8.9 build; forge-legacy (1.6.4, 1.5.2)
mojang-compat/   version-specific Minecraft calls in Mojang names
bukkit-plugin/   Bukkit (Spigot, Paper)
tests/, tools/   tests, the test harness that runs real servers and clients, benchmarks
                 (Python; tools/mcdata reads and writes world files for them)
docs/
```

## License

MIT ([LICENSE](LICENSE)). Every jar includes sqlite-jdbc (Apache License 2.0) with SQLite
(public domain), and the engine's LZ4 and xxHash code follows lz4-java (Apache License 2.0)
and the LZ4 and xxHash libraries (BSD 2-Clause License), and its deflate is JZlib's (BSD 3-Clause
License), based on zlib (zlib License): see
[THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt), which every jar also carries.

NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.
