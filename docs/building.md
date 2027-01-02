# Building from source

Each mod build also builds the engine (`core/`) and embeds it. Which project builds which
jar, and the exact loader versions, are in the CI matrix (`.github/workflows/build.yml`)
and [version coverage](versions.md); [mod architecture](mod-architecture.md) explains how
the projects share their code.

| Project | Gradle runs on | Jars |
|---|---|---|
| `core/` | JDK 17+ | `build/libs/dragonbackup-cli.jar` (the engine and command-line tool) |
| `fabric-mod/` | JDK 21 (25 for Minecraft 26.x) | Fabric, every jar |
| `neoforge-mod/` | JDK 21+ | NeoForge, every jar |
| `forge-modern/` | JDK 21+ | Forge 1.17.1-1.20.1 |
| `forge-1165/` | JDK 17-24 | Forge 1.14.4-1.16.5 |
| `forge-1202/` | JDK 17-24 | Forge 1.20.2-1.21.10 |
| `forge-12111/` | JDK 21 or 25 | Forge 1.21.11 and 26.x |
| `forge-mod/`, `forge-1122/` | JDK 25 | Forge 1.7.10, 1.12.2 |
| `forge-1102/` | JDK 17-24 | Forge 1.10.2, 1.8.9 |
| `forge-legacy/` | JDK 21 | Forge 1.6.4, 1.5.2 |
| `bukkit-plugin/` | JDK 21 | Bukkit (Spigot, Paper) |

Gradle downloads the Java toolchains the jars are compiled for (8, 17, 21 or 25), and the
first build of each Minecraft version downloads its files (about 400 MB for the Forge
versions built with RetroFuturaGradle).

In the jar names below, `<version>` is Dragon Backup's version (`mod_version` in each
project's `gradle.properties`; [Versions](#versions)).

## The engine

```bash
cd core
./gradlew test cliJar          # build/libs/dragonbackup-cli.jar
./dragonbackup help            # runs it
```

## Fabric

```bash
cd fabric-mod
./gradlew build                # Minecraft 1.20.1 (gradle.properties)
```

Other versions take their values from the CI matrix:

```bash
python3 tools/build_fabric_matrix.py --task build 1.21.11
# fabric-mod/build/dist/dragonbackup-<version>-mc.1.21.11-fabric.jar
```

Version-specific API calls live in `fabric-mod/src/compat/<feature>-<variant>/`; the
build picks one variant per feature by Minecraft version (see `fabric-mod/build.gradle`).

## NeoForge

```bash
cd neoforge-mod
./gradlew build -Pminecraft_version=1.21.1 -Pneo_version=21.1.252 -Pjava_release=21
# build/dist/dragonbackup-<version>-mc.1.21.1-neoforge.jar
```

## Forge 1.17.1-1.20.1

```bash
cd forge-modern
./gradlew build -Pminecraft_version=1.20.1 -Pforge_version=47.4.10 -Pjava_release=17
# build/dist/dragonbackup-<version>-mc.1.20.1-forge.jar
```

## Forge 1.14.4-1.16.5

```bash
cd forge-1165
./gradlew build
# build/dist/dragonbackup-<version>-mc.1.16.5-forge.jar
./gradlew build -Pminecraft_version=1.15.2 -Pforge_version=31.2.57
# build/dist/dragonbackup-<version>-mc.1.15.2-forge.jar
```

## Forge 1.20.2 and later

```bash
cd forge-1202
./gradlew build -Pminecraft_version=1.21.1 -Pforge_version=52.1.0 -Pjava_release=21
# build/dist/dragonbackup-<version>-mc.1.21.1-forge.jar

cd forge-12111
./gradlew build -Pminecraft_version=26.4.1 -Pforge_version=68.0.2 -Pjava_release=25
# build/dist/dragonbackup-<version>-mc.26.4.1-forge.jar
```

## Forge 1.7.10 and 1.12.2

CI builds these two with RetroFuturaGradle on JDK 25:

```bash
cd forge-mod      # 1.7.10
./gradlew build
# build/dist/dragonbackup-<version>-mc.1.7.10-forge.jar

cd forge-1122     # 1.12.2
./gradlew build
# build/dist/dragonbackup-<version>-mc.1.12.2-forge.jar
```

## Forge 1.10.2 and 1.8.9

`forge-1102` builds `forge-1122`'s sources with Unimined:

```bash
cd forge-1102
./gradlew build                      # build/dist/dragonbackup-<version>-mc.1.10.2-forge.jar
./gradlew build -Pmc_version=1.8.9   # build/dist/dragonbackup-<version>-mc.1.8.9-forge.jar
```

## Forge 1.6.4 and 1.5.2

```bash
cd forge-legacy
./gradlew build                      # build/dist/dragonbackup-<version>-mc.1.6.4-forge.jar
./gradlew build -Pmc_version=1.5.2   # build/dist/dragonbackup-<version>-mc.1.5.2-forge.jar
```

## Bukkit

```bash
cd bukkit-plugin
./gradlew build                      # build/dist/dragonbackup-<version>-bukkit.jar
```

## Versions

Every jar (each loader's, the plugin and the command-line tool) has the same version: the
code is the same. It follows [Semantic Versioning](https://semver.org): MAJOR.MINOR.PATCH,
with `-beta.1` or `-rc.1` after it for a pre-release.

- **PATCH** (0.1.1): fixes only; no new settings, commands or store format.
- **MINOR** (0.2.0): new features, settings and commands, or a new store format. Every
  version reads stores of every earlier format; an older version refuses a store a newer
  one has written, saying so, and never changes it.
- **MAJOR**, from 1.0.0 on: something people rely on goes or changes: a command or a
  setting, reading an old store format, a Minecraft version. Before 1.0.0, MINOR covers
  these too.

The first public release is 0.9.0, published on the beta channel: feature-complete and
well tested, but not yet used widely. Fixes follow as 0.9.1, 0.9.2 and so on; 1.0.0 comes
once commands, settings and the upgrade path have held up in real use for a while.

Every change that people who use the mod would notice gets a line in
[CHANGELOG.md](../CHANGELOG.md), in the same commit as the change, under **Unreleased** at the
top. At a release, that heading becomes the version and its date, and its text becomes the
release notes on GitHub and CurseForge. Changes to tests, tools and docs are left out.

The store format has its own number (`BackupStore.STORE_FORMAT_VERSION`), recorded in each
store; `dragonbackup --version` (or `java -jar <mod jar> --version`) prints both. Rule files
name the version that wrote them.

Release files are named `dragonbackup-<version>-mc.<Minecraft version>-<loader>.jar`, the
plugin `dragonbackup-<version>-bukkit.jar`, and the command-line tool
`dragonbackup-<version>-cli.jar` (`./gradlew packageNamedCli` in `core/`), each in its
project's `build/dist/`. The version also goes into each jar's metadata (`fabric.mod.json`,
`mods.toml`, `mcmod.info`, `plugin.yml`, which Mod Menu and the mod lists show) and its
manifest (`Implementation-Version`). To change it everywhere:

```bash
python3 tools/set_version.py 0.2.0
```

## Tests and tools

The tests and tools are Python 3.10+ (`requirements-dev.txt`); they run the command-line
tool, so build it first:

```bash
(cd core && ./gradlew cliJar)
python3 -m venv .venv && . .venv/bin/activate
pip install -r requirements-dev.txt
python -m pytest -q                  # the CI suite
```

[Testing](testing.md#quick-start) says what to run when, and the game tests' switches.
