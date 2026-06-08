# McBackup — Installation Guide

## Overview

McBackup is a two-part system:

1. **Python backup tool** (`src/mcbackup/`) — performs the actual backup,
   stores chunks with deduplication, and validates restores.
2. **Server mod** — hooks into Minecraft's save cycle, creates a safe
   temp copy of the world, then calls the Python tool as a subprocess.

Two mod variants are provided:

| Mod | MC Versions | Platform | JAR name |
|-----|-------------|----------|----------|
| Fabric mod | 1.20.1 ✅ 1.21.1 1.21.11 | Fabric Loader | `mcbackup-0.1.0-mc.1.21.11-fabric.jar` (per-version build) |
| Forge mod  | 1.7.10      | MinecraftForge | `mcbackup-forge-1710-0.1.0.jar` |

> **Multi-version note:** Fabric 1.20.1 is fully supported. Other Fabric
> versions are included in CI and will be fixed iteratively. See the
> [CI status section](#ci-and-multi-version-status) for per-version detail.

---

## Prerequisites

### Python tool

| Requirement | Minimum |
|---|---|
| Python | 3.8+ |
| Operating system | Linux, macOS, or Windows (WSL recommended for Windows) |

### Fabric mod

| Requirement | Tested version |
|---|---|
| Minecraft | 1.20.1 |
| Java | 21+ (17 minimum) |
| Fabric Loader | 0.18.5+ |
| Fabric API | 0.92.7+1.20.1 |

### Forge mod (1.7.10)

| Requirement | Tested version |
|---|---|
| Minecraft | 1.7.10 |
| Java | 8 (required at runtime) |
| Minecraft Forge | 10.13.4.1614+ |

---

## Single-Player vs Dedicated Server

Yes, both mod variants can be used with **single-player worlds** because
single-player runs an **integrated server** inside the client process.

### What is the same

- The mods call the same Python backup engine.
- The same config file is used (`config/mcbackup.json`).
- The same command family is used in both loaders.

### What is different for single-player

1. Install the mod JAR in the **client** `mods/` folder (not just a server folder).
2. Install Python + `mcbackup` on your **local machine** (where the client runs).
3. Use a Python executable/path that the client process can access.
4. Command permissions depend on cheats/operator status in the local world.

### Quick single-player install paths

- Fabric client mods folder:
  - Linux: `~/.minecraft/mods`
  - macOS: `~/Library/Application Support/minecraft/mods`
  - Windows: `%APPDATA%\\.minecraft\\mods`
- Forge 1.7.10 client mods folder: same locations as above.

> If the mod is installed only on a dedicated server, players do **not** need
> it on their clients (server-side utility mod behavior).

---

## Part 1 — Install the Python Backup Tool

The Python tool must be installed on the **same machine that runs the
Minecraft server**, because the mod calls it as a subprocess.

### Option A — Install from source (recommended for now)

```bash
# Clone the repo if you haven't already
git clone https://github.com/dcc5480/Minecraft-Compression.git
cd Minecraft-Compression

# Install in editable mode so the mcbackup package is importable
pip install -e .
```

If you don't have a `setup.py` / `pyproject.toml` yet, install dependencies
and add the src directory to PYTHONPATH instead:

```bash
pip install -r requirements.txt

# Add to your shell profile, or set it in mcbackup.json (see §Configuration)
export PYTHONPATH=/path/to/Minecraft-Compression/src
```

### Verify the installation

```bash
python3 -m mcbackup --help
```

You should see the McBackup CLI help message.

---

## Part 2 — Fabric Mod (MC 1.20.1)

### Step 1 — Set up a Fabric server

1. Download the Minecraft 1.20.1 server JAR from https://minecraft.net
2. Download the Fabric Loader installer from https://fabricmc.net/use/installer/
3. Run the installer against your server JAR:
   ```bash
   java -jar fabric-installer.jar server -mcversion 1.20.1 -loader 0.18.5 -downloadMinecraft
   ```
4. Download the **Fabric API** (`0.92.7+1.20.1`) from
   https://modrinth.com/mod/fabric-api and place it in the `mods/` folder.

### Step 2 — Install the mod

Copy the Fabric JAR for your exact MC version from `fabric-mod/build/libs/` (or from the
GitHub Actions artifacts) into your server's `mods/` folder.

Example (for MC 1.21.11): `mcbackup-0.1.0-mc.1.21.11-fabric.jar`

```
server/
  mods/
    mcbackup-0.1.0-mc.<mc_version>-fabric.jar  ← add this
    fabric-api-*.jar       ← required dependency
  fabric-server-launch.jar
  server.properties
```

### Step 3 — Configure

On first launch the mod creates `config/mcbackup.json` with defaults.
Edit it to match your setup:

```json
{
  "backupEnabled": true,
  "backupStore": "/var/backups/minecraft",
  "tempCopyBase": "/tmp",
  "validate": true,
  "diffChain": "jump",
  "verbose": false,
  "notifyOpsOnly": true,
  "pythonExecutable": "python3",
  "pythonPath": "/path/to/Minecraft-Compression/src",
  "autoSetupVenv": false,
  "venvPath": null,
  "projectRoot": null
}
```

| Field | Description | Default |
|---|---|---|
| `backupStore` | Where finished backups are stored | `"./backups"` |
| `tempCopyBase` | Where the temporary world copy is created | `"/tmp"` |
| `validate` | Run restore-validation after every backup | `true` |
| `diffChain` | Diff algorithm: `"jump"` or `"linear"` | `"jump"` |
| `verbose` | Log detailed Python output to server console | `false` |
| `notifyOpsOnly` | Send backup result messages only to ops | `true` |
| `pythonExecutable` | Python command or absolute path | `"python3"` |
| `pythonPath` | Value to set as `PYTHONPATH` env var | `null` |
| `autoSetupVenv` | Auto-create/use a venv before first backup | `false` |
| `venvPath` | Custom venv directory path | `null` (`<projectRoot>/.venv`) |
| `projectRoot` | Minecraft-Compression repository root | `null` (auto-detected) |

### Optional: First-run venv bootstrap (recommended)

If you keep `Minecraft-Compression` next to your Minecraft instance or modpack,
you can let the mod create and use an isolated venv automatically.

Set:

```json
{
  "pythonExecutable": "python3",
  "projectRoot": "./Minecraft-Compression",
  "autoSetupVenv": true,
  "autoCloneRepo": false,
  "venvPath": null,
  "pythonPath": null
}
```

Behavior on first backup:
1. Create venv at `<projectRoot>/.venv` (or `venvPath` if set)
2. Upgrade `pip` in that venv
3. Install dependencies from `<projectRoot>/requirements.txt` if present
4. Execute `python -m mcbackup ...` using the venv interpreter

This keeps dependencies project-local instead of system-wide.

If you want the mod to clone the repository for the user, also set:

```json
{
  "projectRoot": "./Minecraft-Compression",
  "autoCloneRepo": true,
  "gitExecutable": "git",
  "repositoryUrl": "https://github.com/dcc5480/Minecraft-Compression.git"
}
```

`git` must be available on the host system. If the target directory already exists,
the mod will not overwrite it.

#### Apple Silicon (M1/M2/M3) Note

If you see import errors like `ImportError: dlopen(...blake3...so, 0x0002): 
incompatible architecture (have 'x86_64', need 'arm64')`, see the separate guide:

➜ [Python venv Architecture on Apple Silicon](python-venv-architecture.md)

This is a macOS-specific architecture mismatch issue that requires recreating the venv
with the correct architecture (usually x86_64 under Rosetta 2 to match Minecraft Java).

### Relative path behavior

Relative paths like `./backups`, `./Minecraft-Compression`, and `./world` are resolved
relative to the Minecraft process working directory:

1. Dedicated server: the server root directory
2. Singleplayer/integrated server: the game instance directory containing `saves/`, `config/`, and `mods/`

### Singleplayer troubleshooting

If the mod does not appear in the in-game mod list or `/mcbackup` is missing:
1. Confirm the JAR matches your exact Minecraft version (for example, `mcbackup-0.1.0-mc.1.21.11-fabric.jar`).
2. Confirm `fabric-api` for the same MC version is in `mods/`.
3. Open `logs/latest.log` and search for `mcbackup` and `Registered command callback`.
4. Ensure `config/mcbackup.json` exists and `backupEnabled` is `true`.
5. In singleplayer, enable cheats or operator permissions so the command can be used.

### Step 4 — Start the server and run a backup

```
/mcbackup start
```

Other useful commands:

```text
/mcbackup start environment
/mcbackup start all
/mcbackup list [page]
/mcbackup list environment [page]
/mcbackup restore help <page>
/mcbackup restore <world snapshot> [environment snapshot]
/mcbackup restore environment <environment snapshot>
/mcbackup restore confirm
```

`/mcbackup start environment` creates only an environment snapshot for the current instance and does not create a world snapshot.

`/mcbackup start all` backs up every valid world under `saves/` after a 60-second warning/confirm cycle.

`/mcbackup restore help <page>` is the recommended place to read the restore instructions in game before confirming a restore.

Monitor `logs/latest.log` for progress. A successful backup logs:

```
[McBackup] Backup complete (42s).
```

---

## Part 3 — Forge Mod (MC 1.7.10)

### Step 1 — Set up a Forge 1.7.10 server

1. Download the Forge 1.7.10 installer from
   https://files.minecraftforge.net/net/minecraftforge/forge/index_1.7.10.html
   (recommended build: **10.13.4.1614**)
2. Run the installer in server mode:
   ```bash
   java -jar forge-1.7.10-10.13.4.1614-installer.jar --installServer /path/to/server
   ```
3. Accept the EULA and start the server once to generate folders.

### Step 2 — Install the mod

Copy `mcbackup-forge-1710-0.1.0.jar` into the server's `mods/` folder.

```
server/
  mods/
    mcbackup-forge-1710-0.1.0.jar    ← add this
  minecraft_server.1.7.10.jar
  forge-1.7.10-10.13.4.1614-universal.jar
  server.properties
```

> **Java version:** Minecraft Forge 1.7.10 requires **Java 8** at runtime.
> Verify with `java -version` before starting.

### Step 3 — Configure

Same as the Fabric mod — edit `config/mcbackup.json`:

```json
{
  "backupEnabled": true,
  "worldPath": null,
  "backupStore": "./backups",
  "tempCopyBase": "/tmp",
  "validate": true,
  "backupAllWorldsBeforeEnvironmentRestore": true,
  "diffChain": "jump",
  "verbose": false,
  "notifyOpsOnly": true,
  "pythonExecutable": "python3",
  "pythonPath": "/path/to/Minecraft-Compression/src"
}
```

The `worldPath` field is optional. If `null`, the mod auto-detects the
world directory from the server's save handler. Set it explicitly if
auto-detection fails (e.g. `"worldPath": "./world"`).

`backupAllWorldsBeforeEnvironmentRestore` controls whether environment restores first create separate world-only backups for every other valid world under `saves/`. It is enabled by default. If you change it, restart Minecraft or the server before relying on the new value.

### Step 4 — Run a backup

```
/mcbackup start
```

Forge also supports `/mcbackup start environment`, `/mcbackup start all`, `/mcbackup restore help <page>`, and `/mcbackup restore environment <snapshot>`.

---

## Part 4 — Building from Source

### Fabric mod

Requirements: JDK 21 (or 17), internet access (Gradle downloads dependencies).

```bash
cd fabric-mod
./gradlew build
# Output example: build/libs/mcbackup-0.1.0-mc.1.20.1-fabric.jar
```

To build for a different MC version (may fail until API shims are added):

```bash
./gradlew build \
  -Pminecraft_version=1.21.11 \
  -Pyarn_mappings="1.21.11+build.4" \
  -Pfabric_loader_version=0.18.5 \
  -Pfabric_version="0.141.3+1.21.11"
```

### Forge mod (1.7.10)

Requirements: JDK 21+ (RFG auto-downloads a Java 8 toolchain for compilation).

```bash
cd forge-mod
./gradlew build
# Output: build/libs/mcbackup-forge-1710-0.1.0.jar
```

First run downloads ~400 MB of Minecraft assets and deobfuscated sources.
Subsequent builds are fast.

---

## CI and Multi-Version Status

GitHub Actions automatically builds both mods on every push.
Badge: see the [Actions tab](https://github.com/dcc5480/Minecraft-Compression/actions).

### Fabric mod build matrix

| MC Version | Yarn | Fabric API | Status |
|---|---|---|---|
| **1.20.1** | build.10 | 0.92.7 | ✅ Stable |
| 1.21.11 | build.4 | 0.141.3 | 🔧 WIP |
| 1.21.1 | build.3 | 0.138.4 | 🔧 WIP |
| 1.19.4 | build.2 | 0.87.2 | 🔧 WIP |
| 1.18.2 | build.4 | 0.77.0 | 🔧 WIP |
| 1.16.5 | build.10 | 0.42.0 | 🔧 Needs `Text.of` shim |
| 1.14.4 | build.18 | 0.28.4 | 🔧 Needs `LiteralText` + path shims |
| 1.14.1 | build.10 | 0.28.4 | 🔧 Needs `LiteralText` + path shims |

**WIP** versions use `continue-on-error: true` — they don't block CI.
  
### What needs fixing per version group

| MC versions | API differences that need shims |
|---|---|
| 1.18.2 – 1.21.11 | Mostly API-stable with 1.20.1; minor signature changes expected |
| 1.16.5 – 1.17.1 | `WorldSavePath` not available → use `server.getFile(worldName)` |
| 1.14.1 – 1.15.2 | `Text.of()` → `new LiteralText()`; different command registration |

### How MC version compatibility is managed

Each MC version requires a separate compiled JAR because:
- **Yarn mappings** are version-specific (class/method names differ per version)
- **Fabric API** is version-scoped (each MC version has its own release series)
- The Minecraft game JAR changes between versions, so remapping produces
  different bytecode even for identical source

To add support for a new version:
1. Find the correct `yarn_mappings`, `fabric_loader_version`, and `fabric_version`
   for the target MC version from https://maven.fabricmc.net
2. Add an entry to the matrix in `.github/workflows/build.yml`
3. Run the build locally: `./gradlew build -Pminecraft_version=X.Y.Z ...`
4. Fix any API changes (usually 1–5 method/class name updates)

---

## Troubleshooting

### `python3: command not found` in server logs

Set `pythonExecutable` to the full path:
```json
{ "pythonExecutable": "/usr/bin/python3" }
```

### `ModuleNotFoundError: No module named 'mcbackup'`

Set `pythonPath` to the `src/` directory of the repo:
```json
{ "pythonPath": "/path/to/Minecraft-Compression/src" }
```

### Backup copy fails (`cp: cannot create...`)

Set `tempCopyBase` to a directory with enough space and write permission:
```json
{ "tempCopyBase": "/data/tmp" }
```

### Forge: `java.lang.UnsupportedClassVersionError`

The server is running Java 17+. Forge 1.7.10 requires **Java 8**.
Set `JAVA_HOME` or the server launch script to use a Java 8 JRE.

### Validation failed — temp copy preserved

When the Python tool exits with code 2 (validation failure), it writes a
JSON file to `tempCopyBase/mcbackup_notify_<timestamp>.json` and keeps the
temp copy. Check:
1. The notify JSON for the failure reason
2. The temp copy to manually inspect what was backed up
3. The server log for Python process output

Delete the temp copy once you've identified the issue.

### Environment restore notes

- Environment restores are prepared while the game is still running, but the final swap only happens after the Minecraft process exits.
- The restore confirmation window is 10 minutes.
- By default, environment restores also create pre-restore world-only backups for every other valid world under `saves/`.
