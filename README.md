<img src="docs/images/logo.png" width="128" alt="Dragon Backup's logo: a purple dragon on a hoard of gold">

# Dragon Backup

Dragon Backup is a Minecraft Java Edition mod that backs up your worlds while you play. It
takes so little space that you can back up a world every hour you play for months, and all
of those backups together usually take about as much space as the world itself. So you can
keep every backup, and go back to an earlier time whenever something in your world needs
undoing.

Backup tools that copy or zip the whole world need that much space again for every backup,
so most people can keep only a few. Dragon Backup stores only the chunks and files that
changed since the most recent backup, mostly as small differences. Any backup can still be used
to restore the world as it was: the data of every chunk and every other file in the backup
comes back exactly ([what that covers](docs/validation.md#what-byte-exact-means)).

As an example, we imported six and a half years of a modded 1.7.10 server's backups of its
world: 147 distinct copies, plus repeats of them that take no extra space. Dragon Backup
holds them all in 6.9 GiB, less than the world itself takes today. For comparison, the
server's rsnapshot backups, which store each unchanged file only once, kept 82 of these
copies in 36 GiB: on average, each added about 0.34 GiB on top of the latest world, though
some copies were hours apart and others weeks.

Today the world is 8.5 GiB. An hourly backup of it takes about 13 seconds and, in an hour
when little changed, adds about 450 KiB. Exploring or traveling adds more, since every new
chunk is stored whole, and so can mods that change the world on their own. Treat these
numbers as a rough estimate, not a guarantee
([details](docs/java-engine.md#six-years-of-a-modded-server)).

> **AI disclosure:** AI tools were used to generate the code and docs of this mod. The code has
> not undergone human review, but it has been tested very thoroughly. See
> [how AI was used](#how-ai-was-used).

![A village, with chat showing that a backup of the 130.1 MiB world took 2 seconds and added 290.0 KiB](docs/images/backup-done.jpg)

*A backup during play. This one took 2 seconds and added 290 KiB for a world of 130 MiB.*

## Features

- **A backup every hour of play.** Backups start on their own once the mod is installed;
  there is nothing to turn on. The schedule counts only time the world is running, so a
  paused game or a stopped server does not pile up identical backups. Each world can have
  its own schedule (`/dragonbackup schedule 2 30`: every 2 hours 30 minutes), and
  `/dragonbackup start` backs up at any time.
- **No waiting.** Dragon Backup saves the world and makes a quick copy of it, then backs up
  the copy while you keep playing. The game never stops: while the copy is made, it only
  holds off writing the world to disk.
- **Backups are verified.** Each backup is compared with the world before it counts as
  done, so any backup that succeeded can restore the world exactly. Stored backups are then
  checked again, a part after each backup, for damage such as a failing disk causes, and
  [repaired where possible](docs/storage.md#damaged-backups) from the world or a second copy.
- **Restores of a whole world, part of it, or single files.** You can recover the whole
  world, the game folder (mods and configs), a rectangle of chunks (a griefed base, say) or
  one player's inventory. A restore writes only the files and chunks that differ,
  so going back a few hours takes seconds even in a large world. Every restore first backs up what it replaces, so it can be undone.
- **Copies on another drive or in the cloud.** Dragon Backup can keep a second, complete copy
  of all your backups ([mirrors](docs/storage.md#mirrors)), brought up to date after each one:
  on another drive, on a network drive, or in a folder that Google Drive, OneDrive, iCloud Drive
  or Dropbox uploads for you. If the computer is lost, you can restore from that copy.
- **Backups include mods and configs.** The game or server folder is backed up along with
  the world, so you can also undo a mod or config change. A setting turns this off.
- **Customizable.** You can change where backups are stored, how often they run, who on a server may use them, what they leave out,
  and how much processing power and memory they use, all in the
  [settings](docs/settings.md).
- **Usable without the game.** A [command-line tool](docs/command-line.md) can list, check,
  restore and edit backups, and import backups made with other tools.
- **Support for Fabric, NeoForge, Forge and Bukkit:** Fabric 1.14.1-26.4.1 (every
  release), NeoForge 1.20.3-26.4.1, Forge 1.5.2-26.4.1 (most releases), Bukkit (Spigot, Paper) 1.8.8 and
  later ([version coverage](docs/versions.md)). Modded worlds included.
- **Nothing else to install.** The backup engine is inside the jar and runs on the game's
  own Java. On a server, only the server needs the mod: players can join without it.

## Restoring part of a world

Did a creeper, a griefer or a mod's machine destroy something? You can restore only the chunks
around it, and keep everything that was done elsewhere since.

| | |
|---|---|
| ![A village](docs/images/village-before.jpg) 1. The village when it was backed up. | ![A crater where the village was](docs/images/village-destroyed.jpg) 2. After the explosion. |
| ![Most of the village stands again, with straight edges against the crater](docs/images/village-part-restored.jpg) 3. Only the chunks you choose are restored. Here, that is part of the village. | ![The whole village stands again inside the crater](docs/images/village-restored.jpg) 4. A second restore brings back the rest of the village. |

## Getting started

The first release, 0.9.0, is not out yet, so there is nothing to download so far. Until then,
you can [build the jars yourself](docs/building.md).

1. [Install](docs/install.md) the jar for your loader and Minecraft version in `mods/`
   (Bukkit: `plugins/`). Fabric also needs Fabric API.
2. Start the game or server and open a world. It is backed up every hour of play;
   `/dragonbackup start` backs it up now.
3. `/dragonbackup list` shows your backups; `/dragonbackup restore help` explains restores.
4. See the [guide](docs/guide.md) for more on how to use Dragon Backup.

Backups are kept in `dragon_backups/` in the game or server folder.

## Documentation

For players and server operators:

- [Installing](docs/install.md): which jar you need, and where to put it
- [Using Dragon Backup: a guide](docs/guide.md): commands, backing up, scheduling, restoring
- [Settings](docs/settings.md): what you can change, and the defaults
- [What is backed up](docs/what-is-backed-up.md): rules, the private section, sharing backups
- [Where backups are kept](docs/storage.md): space, other drives, copies in the cloud, a full disk
- [Troubleshooting](docs/troubleshooting.md)
- [Files and folders](docs/files.md), [the command-line tool](docs/command-line.md),
  [version coverage](docs/versions.md), [validation](docs/validation.md),
  [test results](docs/results.md)

For developers: [building](docs/building.md), [testing](docs/testing.md),
[mod architecture](docs/mod-architecture.md), [how the mods run the engine](docs/mod-interface.md),
[the engine](docs/java-engine.md), [chunk diffs](docs/chunk_diff.md),
[future work](docs/future-work.md) and [ideas for smaller backups](docs/size-ideas.md).

To report a problem, suggest something or help with the code, see
[CONTRIBUTING.md](CONTRIBUTING.md). [CHANGELOG.md](CHANGELOG.md) lists what changed in each
version, and [SECURITY.md](SECURITY.md) says how to report a security problem privately.

## How AI was used

AI tools were used to generate code, docs, commit messages, and ideas for this mod. No images
used are AI generated. I chose to use AI coding tools in order to make the project tractable for
me, as this started as a project for personal use. I have carefully thought out and guided the
design and testing of every major feature, placing a particular emphasis on avoiding data loss,
privacy and security, and efficient implementation.

The code has not undergone human review, but it has been tested very thoroughly, as described in
[testing.md](docs/testing.md), and each backup comes with a validation step that checks that it
can be restored exactly.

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

The logo was drawn by dcc5480.

NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.
