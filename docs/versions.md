# Version coverage

Which jar runs which Minecraft version, and how each is tested. The CI matrix in
`.github/workflows/build.yml` is the source: every jar declares the range in its mod
metadata (`minecraft_range`, and for Forge and NeoForge the oldest loader build,
`loader_min`), and the server and singleplayer tests run it at both ends of the range
(`tested_versions`; see [testing](testing.md)). `tests/ci/test_harness_versions.py` checks
that the matrix entries agree with each other.

The backup engine itself reads and writes every Java Edition world format, from Alpha to
26.x, whichever jar runs it.

## Fabric (Fabric Loader + Fabric API)

Jars are named `dragonbackup-0.9.0-mc.<version>-fabric.jar` after the version they were
built for. Together they cover every release from 1.14.1 to 26.3.

| Jar | Minecraft versions | Also tested on |
|---|---|---|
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

Jars are named `dragonbackup-0.9.0-mc.<version>-neoforge.jar`.

| Jar | Minecraft versions | NeoForge | Also tested on |
|---|---|---|---|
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
| `dragonbackup-0.9.0-mc.26.3-forge.jar` | 26.2-26.3 | 65.1.0+ | 26.2 |
| `dragonbackup-0.9.0-mc.26.1.2-forge.jar` | 26.1-26.1.2 | 62.0.9+ | 26.1 |
| `dragonbackup-0.9.0-mc.1.21.11-forge.jar` | 1.21.11 | 61.2.0+ | |
| `dragonbackup-0.9.0-mc.1.21.10-forge.jar` | 1.21.6-1.21.10 | 56.0.9+ | 1.21.6 |
| `dragonbackup-0.9.0-mc.1.21.1-forge.jar` | 1.20.6-1.21.5 | 50.2.0+ | 1.20.6, 1.21.5 |
| `dragonbackup-0.9.0-mc.1.20.4-forge.jar` | 1.20.3-1.20.4 | 49.0.2+ | 1.20.3 |
| `dragonbackup-0.9.0-mc.1.20.2-forge.jar` | 1.20.2 | 48.1.0+ | |
| `dragonbackup-0.9.0-mc.1.20.1-forge.jar` | 1.20-1.20.1 | 46.0.14+ | 1.20 |
| `dragonbackup-0.9.0-mc.1.19.2-forge.jar` | 1.19-1.19.4 | 41.1.0+ | 1.19, 1.19.4 |
| `dragonbackup-0.9.0-mc.1.18.2-forge.jar` | 1.18-1.18.2 | 38.0.17+ | 1.18 |
| `dragonbackup-0.9.0-mc.1.17.1-forge.jar` | 1.17.1 | 37.1.1+ | |
| `dragonbackup-0.9.0-mc.1.16.5-forge.jar` | 1.16.1-1.16.5 | 32.0.108+ | 1.16.1 |
| `dragonbackup-0.9.0-mc.1.15.2-forge.jar` | 1.14.4-1.15.2 | 28.2.26+ | 1.14.4 |
| `dragonbackup-0.9.0-mc.1.12.2-forge.jar` | 1.12.2 | 14.23.5.2860 | |
| `dragonbackup-0.9.0-mc.1.10.2-forge.jar` | 1.10.2 | 12.18.3.2511 | |
| `dragonbackup-0.9.0-mc.1.8.9-forge.jar` | 1.8.9 | 11.15.1.2318 | |
| `dragonbackup-0.9.0-mc.1.7.10-forge.jar` | 1.7.10 | 10.13.4.1614+ | |
| `dragonbackup-0.9.0-mc.1.6.4-forge.jar` | 1.6.4 | 9.11.1.1345 | |
| `dragonbackup-0.9.0-mc.1.5.2-forge.jar` | 1.5.2 | 7.8.1.738 | |

Not covered: Forge 1.9.4, 1.11.2, 1.13-1.14.3 and before 1.5.2 (the engine's command line still
backs up their worlds).

## Bukkit (Spigot, Paper and forks)

`dragonbackup-0.9.0-bukkit.jar` uses only the Spigot API calls of 1.8.8, so one jar runs
on 1.8.8 and later. Where they exist it also calls a few of the server's own classes by
reflection, and does without them elsewhere: on 1.8, the wait for chunk writes after a save;
on Paper 1.19.4+ and Spigot 1.18+, the waits for the storage threads that let the save
before a backup leave out the disk flush (Paper's own; Minecraft's, found by type, on
Spigot), and on Spigot 1.16-1.17 the region files' channels, wrapped so their save forces
none and does not wait for the disk (see mod-architecture.md). Tested on Paper 1.8.8, 1.12.2, 1.21.1 and 26.3, Purpur 1.21.11 and
26.3, and Spigot 1.21.1. Folia is not supported yet ([future work](future-work.md)).

## Command line

The engine's command-line interface (`java -jar` on any mod jar)
backs up, restores, imports and validates worlds of every format without a running game.
