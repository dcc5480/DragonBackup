# Installing Dragon Backup

Dragon Backup is a mod for Fabric, NeoForge and Forge, and a plugin for Bukkit servers
(Spigot, Paper). It needs nothing else: the backup engine is inside the jar and runs on the
game's own Java. It works in singleplayer and on dedicated servers; on a server, players do
not need it on their own game.

## 1. Find your Minecraft version and loader

Mods are made for one **loader** (the program that loads mods: Fabric, NeoForge or Forge)
and one Minecraft version, so start by finding which ones your game uses. If you play a
modpack, it already has a loader.

- **In your launcher:** most launchers (CurseForge, Prism, MultiMC, the Modrinth app,
  ATLauncher) show the Minecraft version and loader on the pack's or instance's page.
- **In the game:** the title screen shows the Minecraft version in its bottom-left corner,
  and with Forge or NeoForge, the loader's name and version and the number of mods. A
  **Mods** button on the title screen means Forge or NeoForge (or Fabric with the Mod Menu
  mod). On most versions the F3 screen's first line names the loader too, after the
  version.
- **A server:** the server's start-up log names the version and loader in its first lines.

## 2. Download the jar for them

The first release, 0.9.0, is not out yet, so there is nothing to download so far. Until then,
you can [build the jars yourself](building.md).

| Loader | Minecraft versions |
|---|---|
| Fabric (with Fabric API) | every release from 1.14.1 to 26.4.1 |
| NeoForge | 1.20.3-26.4.1 |
| Forge | 1.14.4-1.15.2, 1.16.1-1.16.5, 1.17.1, 1.18-26.4.1 |
| Forge | 1.12.2, 1.10.2, 1.8.9, 1.7.10, 1.6.4, 1.5.2 |
| Bukkit: Spigot, Paper and forks (not Folia yet) | 1.8.8 and later |

Jars are named after the Dragon Backup version, the Minecraft version they were built for,
and the loader: `dragonbackup-<version>-mc.1.20.1-forge.jar`, or
`dragonbackup-<version>-bukkit.jar` for the plugin. Most jars cover several Minecraft
versions; [version coverage](versions.md) lists the jar for each version and the oldest
loader build it needs.

## 3. Put it in `mods/`

`mods/` is in the **game folder**: the folder that holds `saves/`, `config/` and
`options.txt`. Each launcher instance or modpack has its own.

- **The easiest way to find it, in any launcher:** in the game, open Options, then Resource
  Packs (Texture Packs before 1.6), then **Open Pack Folder**. That opens `resourcepacks/` inside the game folder;
  `mods/` is beside it (create it if it is not there). Most launchers also have an
  "Open folder" button on the instance.
- **The official launcher** keeps the game folder at:
  - Windows: `%APPDATA%\.minecraft`
  - macOS: `~/Library/Application Support/minecraft`
  - Linux: `~/.minecraft`
- **A dedicated server:** the server folder (beside the server jar).

Then, for your loader:

- **Fabric:** put the Dragon Backup jar and the Fabric API jar for the same Minecraft version
  (https://modrinth.com/mod/fabric-api) in `mods/`. Without a loader yet, install Fabric for
  your version first (https://fabricmc.net/use/installer/).
- **NeoForge or Forge:** put the Dragon Backup jar in `mods/`. Without a loader yet, install
  NeoForge (https://neoforged.net) or Forge (https://files.minecraftforge.net) for your
  version, at least the build listed in [version coverage](versions.md). Forge 1.12.2 and
  older run only on Java 8. For Forge 1.6.4 and 1.5.2, use the "legacy" installers Forge
  re-released; a Forge 1.5.2 server also needs `deobfuscation_data_1.5.2.zip` in its `lib/`
  folder (the Internet Archive keeps one; Forge checks its SHA-1,
  `446e55cd986582c70fcf12cb27bc00114c5adfd9`), since the site it would download it from is
  gone.
- **Paper, Spigot and other Bukkit servers:** put the jar in the server's `plugins/` folder.
  The plugin backs up every world the server has loaded (the main world, its nether and end,
  and worlds added by plugins such as Multiverse) as one snapshot, and restores them
  together.

## 4. Start the game

Start the game (or server) and open a world. Dragon Backup backs it up once an hour of play
from then on; `/dragonbackup start` backs it up now. See [using Dragon Backup](guide.md).

The first start creates Dragon Backup's settings file, `config/dragonbackup/dragonbackup.json`
in the game folder (on Bukkit, `plugins/DragonBackup/dragonbackup.json`), with every setting
at its default. You can change nearly everything there: where backups are kept, how often
they run, who may use them, and how much processing power and memory they use. See
[settings](settings.md).

If `/dragonbackup` does not appear, see [troubleshooting](troubleshooting.md).
