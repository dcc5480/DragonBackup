# Versions

This page lists which Dragon Backup jar to use for each Minecraft version and mod loader.
To find your Minecraft version and loader, see [installing](install.md). In the tables,
"Also tested on" lists the versions each jar is tested on besides the one it was built for,
and `<version>` in a jar's name is Dragon Backup's own version, such as `1.0.0`.

## Fabric (Fabric Loader + Fabric API)

Jars are named `dragonbackup-<version>-mc.<version>-fabric.jar` after the version they were
built for. Together they cover every release from 1.14.1 to 26.4.1.

| Jar | Minecraft versions | Also tested on |
|---|---|---|
| 26.4.1 | 26.4-26.4.1 | 26.4 |
| 26.3 | 26.2-26.3 | 26.2 |
| 26.1.2 | 26.1-26.1.2 | 26.1 |
| 1.21.11 | 1.21.11 | |
| 1.21.10 | 1.21.6-1.21.10 | 1.21.6 |
| 1.21.5 | 1.21.2-1.21.5 | 1.21.2 |
| 1.21.1 | 1.20.5-1.21.1 | 1.20.5, 1.21 |
| 1.20.4 | 1.20.3-1.20.4 | 1.20.3 |
| 1.20.1 | 1.20-1.20.2 | 1.20, 1.20.2 |
| 1.19.4 | 1.19-1.19.4 | 1.19 |
| 1.18.2 | 1.18-1.18.2 | 1.18 |
| 1.17.1 | 1.17-1.17.1 | 1.17 |
| 1.16.5 | 1.16-1.16.5 | 1.16 |
| 1.14.4 | 1.14.2-1.15.2 | 1.14.2, 1.15.2 |
| 1.14.1 | 1.14.1 | |

## NeoForge

Jars are named `dragonbackup-<version>-mc.<version>-neoforge.jar`.

| Jar | Minecraft versions | NeoForge | Also tested on |
|---|---|---|---|
| 26.4.1 | 26.4-26.4.1 | 26.4.0.34-beta+ | 26.4 |
| 26.3 | 26.2-26.3 | 26.2.0.88+ | 26.2 |
| 26.1.2 | 26.1-26.1.2 | 26.1.0.19-beta+ | 26.1 |
| 1.21.11 | 1.21.11 | 21.11.45+ | |
| 1.21.10 | 1.21.6-1.21.10 | 21.6.20-beta+ | 1.21.6 |
| 1.21.1 | 1.20.5-1.21.5 | 20.5.21-beta+ | 1.20.5, 1.20.6, 1.21.5 |
| 1.20.4 | 1.20.3-1.20.4 | 20.3.8-beta+ | 1.20.3 |

Not covered: 1.20.2 (ModDevGradle cannot set up NeoForge 20.2). NeoForge for 1.20.5 only
ever had beta builds; the 1.21.1 jar is tested on the last one.

## Forge

| Jar | Minecraft versions | Forge | Also tested on |
|---|---|---|---|
| `dragonbackup-<version>-mc.26.4.1-forge.jar` | 26.4-26.4.1 | 67.0.8+ | 26.4 |
| `dragonbackup-<version>-mc.26.3-forge.jar` | 26.2-26.3 | 65.1.0+ | 26.2 |
| `dragonbackup-<version>-mc.26.1.2-forge.jar` | 26.1-26.1.2 | 62.0.9+ | 26.1 |
| `dragonbackup-<version>-mc.1.21.11-forge.jar` | 1.21.11 | 61.2.0+ | |
| `dragonbackup-<version>-mc.1.21.10-forge.jar` | 1.21.6-1.21.10 | 56.0.9+ | 1.21.6 |
| `dragonbackup-<version>-mc.1.21.1-forge.jar` | 1.20.6-1.21.5 | 50.2.0+ | 1.20.6, 1.21.5 |
| `dragonbackup-<version>-mc.1.20.4-forge.jar` | 1.20.3-1.20.4 | 49.0.2+ | 1.20.3 |
| `dragonbackup-<version>-mc.1.20.2-forge.jar` | 1.20.2 | 48.1.0+ | |
| `dragonbackup-<version>-mc.1.20.1-forge.jar` | 1.20-1.20.1 | 46.0.14+ | 1.20 |
| `dragonbackup-<version>-mc.1.19.2-forge.jar` | 1.19-1.19.4 | 41.1.0+ | 1.19, 1.19.4 |
| `dragonbackup-<version>-mc.1.18.2-forge.jar` | 1.18-1.18.2 | 38.0.17+ | 1.18 |
| `dragonbackup-<version>-mc.1.17.1-forge.jar` | 1.17.1 | 37.1.1+ | |
| `dragonbackup-<version>-mc.1.16.5-forge.jar` | 1.16.1-1.16.5 | 32.0.108+ | 1.16.1 |
| `dragonbackup-<version>-mc.1.15.2-forge.jar` | 1.14.4-1.15.2 | 28.2.26+ | 1.14.4 |
| `dragonbackup-<version>-mc.1.12.2-forge.jar` | 1.12.2 | 14.23.5.2860 | |
| `dragonbackup-<version>-mc.1.10.2-forge.jar` | 1.10.2 | 12.18.3.2511 | |
| `dragonbackup-<version>-mc.1.8.9-forge.jar` | 1.8.9 | 11.15.1.2318 | |
| `dragonbackup-<version>-mc.1.7.10-forge.jar` | 1.7.10 | 10.13.4.1614+ | |
| `dragonbackup-<version>-mc.1.6.4-forge.jar` | 1.6.4 | 9.11.1.1345 | |
| `dragonbackup-<version>-mc.1.5.2-forge.jar` | 1.5.2 | 7.8.1.738 | |

Forge itself was never made for Minecraft 1.16, 1.17, 1.20.5 and 1.21.2, so the ranges above start
or skip there.

Not covered: Forge for Minecraft 1.13.2-1.14.3, 1.11-1.11.2, 1.9-1.9.4 and before 1.5.2, and for the
earlier releases beside a covered one (1.12 and 1.12.1, 1.10, 1.8 and 1.8.8, 1.7.2, 1.6.1-1.6.3). The
engine's command line still backs up their worlds.

## Bukkit (Spigot, Paper and forks)

`dragonbackup-<version>-bukkit.jar` uses only the Spigot API calls of 1.8.8, so one jar runs
on 1.8.8 and later. Where they exist it also calls a few of the server's own classes by
reflection, and does without them elsewhere: on 1.8, the wait for chunk writes after a save;
on Paper 1.19.4+ and Spigot 1.18+, the waits for the storage threads that let the save
before a backup leave out the disk flush (Paper's own; Minecraft's, found by type, on
Spigot), and on Spigot 1.16-1.17 the region files' channels, wrapped so their save forces
none and does not wait for the disk (see [mod architecture](mod-architecture.md#bukkit-spigot-paper)). Tested on Paper 1.8.8, 1.12.2, 1.16.5, 1.17.1, 1.18.2, 1.19.4, 1.20.6,
1.21.1, 26.3 and 26.4.1, Purpur 1.21.11 and 26.4.1, and Spigot 1.16.5, 1.17.1, 1.18.2, 1.20.4, 1.21.1 and 26.4.1. Folia is not supported yet ([future work](future-work.md)).

## Command line

Every jar is also the [command-line tool](command-line.md) (`java -jar` on any mod jar),
which needs only Java 8 or newer. It backs up, restores, imports and validates worlds of the
formats below without a running game, including worlds of versions no jar runs on.

## World formats

Whichever jar runs it, the backup engine stores Java Edition worlds this way:

- **Region files**, Anvil (`.mca`, Minecraft 1.2 and later) and McRegion (`.mcr`, Beta 1.3
  to 1.1), are stored chunk by chunk, as diffs of each chunk's previous version.
- **Older worlds** (Alpha to Beta 1.2) keep each chunk in a file of its own, and are stored
  as files, each as a diff of its previous version.
- **Everything else** in a world or game folder is stored as files.

Tested: chunks saved by Minecraft itself, from 1.5.2 to 26.3, in the CI tests, and McRegion
and Alpha worlds converted from real 1.7.10 chunks (no official server exists before 1.2.5
to make them): McRegion in the CI tests, Alpha in the size benchmarks. Bedrock Edition worlds
are not supported.

## How the versions are tested

For developers adding a version: the CI matrix in `.github/workflows/build.yml` is the
source of these tables. Every jar declares its range in its mod metadata (`minecraft_range`,
and for Forge and NeoForge the oldest loader build, `loader_min`). The server and
singleplayer tests run each jar at both ends of its range (`tested_versions`; see
[testing](testing.md)), and `tests/ci/test_harness_versions.py` checks that the matrix
entries agree with each other.
