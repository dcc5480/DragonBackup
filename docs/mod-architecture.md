# Mod architecture

How the mods for each loader and Minecraft version are built from shared code, and what
each part does. For developers; how the mods run the engine is in
[mod-interface.md](mod-interface.md), and the engine itself in [java-engine.md](java-engine.md).

## Projects

The mods for different loaders and Minecraft versions share almost all of their code.

| Directory | What it is | Minecraft dependency |
|---|---|---|
| `core/` | The backup engine and its command-line interface. Built as `dragonbackup-cli.jar` and embedded in every mod jar. | none |
| `mod-common/` | Everything the mods do: backup and restore tasks, the engine process, restore swaps, notifications, the `/dragonbackup` command, the schedule, settings. | none (Gson only) |
| `fabric-mod/` | Fabric adapter, one jar per Minecraft version (1.14-26.4.1): `src/main` in Yarn names up to 1.21.11, `src/unobf` in Mojang names from 26.1. | Fabric, Yarn or Mojang names |
| `neoforge-mod/` | NeoForge adapter, one jar per Minecraft version range ([versions](versions.md)). | NeoForge, Mojang names |
| `forge-modern/` | Forge 1.17.1-1.20.1 adapter, one jar per version range. | Forge, Mojang names (reobfuscated to SRG names in the jar) |
| `mojang-compat/` | Version-specific Minecraft calls in Mojang names, one `<feature>-<variant>` folder per variant, shared by `neoforge-mod`, `forge-modern` and the Fabric 26.x build. | Minecraft (Mojang names) |
| `forge-1202/` | Forge 1.20.2-1.21.10 builds of `forge-modern/`'s code (ForgeGradle 6), plus Forge 56's events. | Forge, Mojang names (reobfuscated to SRG names before 1.20.6) |
| `forge-12111/` | Forge 1.21.11 and 26.x builds of `forge-modern/`'s code (ForgeGradle 7). | Forge, Mojang names |
| `forge-1165/` | Forge 1.14.4-1.16.5 builds of `forge-modern/`'s code, plus Forge 31's and 36's server events and 1.15's game calls. | Forge, Mojang member names with MCP class names (reobfuscated to SRG names in the jar) |
| `forge-1122/` | Forge 1.12.2 adapter (the 1.7.10 one with 1.12's renamed packages, chat and command classes). | Forge, MCP names |
| `forge-1102/` | Forge 1.10.2 and 1.8.9 builds of `forge-1122/`'s code (Unimined). | Forge, MCP names |
| `forge-mod/` | Forge 1.7.10 adapter. | Forge, MCP names |
| `forge-legacy/` | Forge 1.6.4 and 1.5.2 adapter (one project, built per version). | Forge, MCP names |
| `bukkit-plugin/` | Bukkit plugin (Spigot, Paper and forks), 1.8.8 and later. | Bukkit API |
| `test-mods/` | The autopilots that drive test clients ([testing.md](testing.md)). | per loader |

How to build each: [building.md](building.md).

In the code, in a snapshot's data and in the files the mods and the engine exchange, the game
folder is called the **environment** (`snapshot_kind` `environment`, `linked_environment_store`).
Everything people read or type says "game folder". Test builds before 2026-12-31 said
"environment" there too: the folder `_environments`, the rule files `environment-backup.txt` and
`environment-restore.txt` and two settings are renamed when they are found
(`PrivateData.gameFolders`, `DragonBackupConfig`).

## Shared code

`mod-common` is compiled into each mod as an extra source directory
(`sourceSets.main.java.srcDir '../mod-common/src/main/java'`), so it has no build of its
own and targets Java 8. It must not reference Minecraft or loader classes. Check this by
compiling it on its own:

```bash
javac --release 8 -d /tmp/common -cp gson-2.2.4.jar $(find mod-common/src -name '*.java')
```

Use Gson 2.2.4 (bundled with 1.7.10) for that check: newer Gson methods such as
`JsonArray.add(String)` do not exist on old versions. Minecraft 1.6.4 bundles Gson 2.2.2;
1.5.2 has none, so its mod jar carries Gson 2.2.4 renamed to
`io.github.dcc5480.dragonbackup.shadow.gson`.

**No interface default or static methods.** Forge 1.5.2 and 1.6.4 read every mod class with
ASM 4, which rejects Java 8 class files, so `forge-legacy` rewrites the compiled classes as
Java 7 class files. Lambdas survive that (Java 7 class files may use invokedynamic, and
these servers run on Java 8), but interface methods with bodies do not; the build fails if
one appears.

**No `System.exit` or `Runtime.halt` outside `ProcessExit`** ([Ending the
process](#ending-the-process)); `tests/ci/test_mod_sources.py` checks it in every project
but `forge-legacy`, whose client exit (Forge 1.5.2 and 1.6.4) calls `System.exit` itself.

### Code map

`mod-common/src/main/java/io/github/dcc5480/dragonbackup/`, by what each class does:

| Area | Classes |
|---|---|
| Backups and restores | `BackupProcess` runs every backup and restore as a task thread: the save, the copy, the engine, the result, the swap; `BackupRequest` is who asked and their note; `ChunkCopier` copies a rectangle of chunks out of live region files for a chunk range backup; `TreeCopy` copies a world folder in Java (Windows backups, moves across drives) and plans the `cp` commands elsewhere; `SingleplayerRestoreFlow` is the state a singleplayer restore shares with the client; `ServerHold` holds the server thread for it on Forge 1.5.2-1.12.2; `RestoreLockout` disconnects players without a level during a restore. |
| The engine | `EmbeddedEngine` extracts the engine and builds its command lines; `ProgressTracker` follows a running operation's progress file, for `/dragonbackup status` and the progress bar; `ProgressEstimate` turns it into a time left; `MirrorSyncs` runs `recompress-jars` and `mod-mirror` after backups; `ProcessExit` ends the process. |
| The save before a backup | `UnforcedSave` leaves the disk flush out of the save (1.16+); `UnforcedChannel` is the region file channel that skips `force()` (Bukkit 1.16-1.17); `SaveKeepAlive` keeps vanilla's watchdog quiet during the save; `LagMeter` measures how the server kept up around each backup. |
| Commands and chat | `DragonBackupCommands` is `/dragonbackup` for every loader; `CommandHelp` is its help; `DragonBackupPermissions` its levels; `ChatPages` cuts long answers into pages that fit the closed chat; `ChatPaths` shows paths relative to the game folder. |
| Settings and state | `DragonBackupConfig` is `dragonbackup.json` ([settings.md](settings.md)); `DragonBackupWorldSettings` is each world's schedule and history (`dragonbackup-worlds.json`); `DragonBackupPlayers` each player's choices (`dragonbackup-players.json`); `RecentProblems` keeps each world's last errors and warnings for `/dragonbackup problems` (`dragonbackup-problems.json`) and tells operators who join, whom it finds by looking at who is online once a second, so no loader needs a join hook; `StoreLocation` records where the backups are, and `StoreMove` moves them when `backupStore` changes; `BackupScheduler` counts world ticks to the next scheduled backup; `Log` is the log sink each loader installs. |
| `platform/` | `ServerPlatform` and `CommandSender` (below); `ServerTaskQueue` runs tasks on the server thread where Minecraft has no executor; `Position` is where a player stands. |

Each loader adds an entry class and a few hooks:

| Loader | Entry | Commands | Client side | Server platform |
|---|---|---|---|---|
| Fabric | `DragonBackupMod` (both sides), `DragonBackupServerMod` (dedicated servers) | `FabricCommands` | `FabricClientHooks`, `MinecraftClientMixin`, `RestoreScreen`; `ClientShutdownCompat` closes the client | `FabricServerPlatform`, `FabricTicks`, `MinecraftServerMixin`, `FabricHooks` (what the mixins call) |
| NeoForge | `DragonBackupNeoForge` | `NeoForgeCommands` | `NeoForgeClient`, `NeoForgeClientTicks` | `NeoForgeServerPlatform`, `NeoForgeTicks` |
| Forge 1.14.4-26.x | `DragonBackupForge` | `ForgeCommands` | `ForgeClient` | `ForgeServerPlatform`, `ForgeServerEvents`, `ForgeTicks` |
| Forge 1.5.2-1.12.2 | `DragonBackupMod` | `BackupCommand` | `ForgeClientHooks`, `RestoreScreen`, `RestoreLoadingScreen` (1.7.10-1.12.2) | `ForgeServerPlatform`, `ForgeTicks`, `VersionCalls` and `ClientCalls` (1.8.9-1.12.2) |
| Bukkit | `DragonBackupPlugin` | (the plugin's command) | | `BukkitServerPlatform`, `VanillaStorage`, `PaperUnloads`, `UnforcedRegionFiles`, `WatchdogKeepAlive` |

Fabric's and the Mojang-name builds' version-specific calls are in classes named
`*Compat` (`ChatCompat`, `SaveCompat`, `SingleplayerCompat`, `VersionCompat`, ...), one
variant per version ([Fabric](#fabric)).

## What an adapter does

A loader adapter implements two small interfaces from `mod-common/.../platform`:

- **`ServerPlatform`**, one per running server:
  - where the world and game folders are;
  - singleplayer or dedicated, and whether this is a client;
  - running a task on the server thread;
  - chat to players or operators;
  - `/save-all flush` + `/save-off`, and `/save-on`;
  - world time;
  - stopping the server, closing the client, or leaving the world.
- **`CommandSender`**, for whoever ran `/dragonbackup` (and each online player): send a
  message, operator check, name, and disconnect a player. While a world or game folder
  restore runs, `RestoreLockout` disconnects every second the players without a Dragon
  Backup level, so no loader needs a join hook.

The adapter also:

1. installs a log sink (`Log.setSink`) and the config folder
   (`DragonBackupConfig.setConfigDirectory`) at startup;
2. registers `/dragonbackup` (alias `/dbackup`) and passes the argument words to
   `DragonBackupCommands.execute` (tab completion: `DragonBackupCommands.complete`);
3. calls `BackupScheduler.onServerTick` every server tick (which also times the ticks for
   `LagMeter`'s line after each backup: [troubleshooting.md](troubleshooting.md#lag));
4. calls `BackupProcess.onServerStarted` when a server has started,
   `BackupProcess.onServerStopping` on the server thread before it saves and closes its worlds,
   and `BackupProcess.onServerShutdownComplete` once it has (Bukkit, which disables plugins
   before that: `onDisabledBeforeWorldsSaved`, which does the first).

**When a world closes during a backup.** Until its copy of the world is complete, a backup needs
the world to stay as it is, and the last save as the world closes would change files under the
copy. So `onServerStopping` cancels a backup that has saving paused, and resumes saving at once,
on the server thread: tasks queued for that thread no longer run by then, and Minecraft before
1.16 saves no chunks while saving is off, so the players' last changes would be lost. The log
says so, and in singleplayer the player is told when a world next opens. A backup whose copy is
complete is left to finish. A restore of only the game folder resumes saving as soon as its copy
of the world is made, since that world stays. From then
on `ServerPlatform.execute` refuses tasks (`IllegalStateException`), since a stopped server
would run them on the caller's thread.
   Deferred restore swaps run there, and a restore still being prepared is cancelled there
   (`cancelRestoreNotReady`; Bukkit's `onDisable` does the same), as it could no longer
   close the world. The restore records that in the restore state as it ends
   (`recordCancelledByClose`), before the worlds are closed or after, and operators are told
   at the next start. The hook must fire after the worlds are closed: Fabric uses a mixin at
   the end of `MinecraftServer.shutdown()`, Forge `FMLServerStoppedEvent` (from Forge 38
   `ServerStoppedEvent`), NeoForge `ServerStoppedEvent`;
5. on clients, calls `SingleplayerRestoreFlow.takeLeaveRequest` and `takeWorldToReopen`
   every client tick, and performs "Save and Quit to Title" and "open world"
   ([Singleplayer restores](#singleplayer-restores)).

Minecraft versions without a server-thread executor (1.7.10 and older), and Forge
1.8.9-1.12.2, queue tasks in a `ServerTaskQueue` and run them from the server tick.

A world (or chunk) restore is prepared in a session folder under the temp-copy base, or,
when that is on another drive than the world, in `.dragonbackup-restore-sessions` beside
the world when its drive has room (`worldRestoreSessionBase`), so the swap renames instead
of copying across drives.

The restore's state file, and a game folder restore's session and what it replaced, are kept
in `.dragonbackup-restore-sessions` in the game folder (`restoreFolder`), never beside it: a
container or a launcher's sandbox may let the game write nowhere else, and what is above a
folder mounted into a container is thrown away with the container. Game folder backups leave
the folder out and swaps keep it in place, whatever the rules say (`environmentExcludePaths`;
the engine's `applyEnvironmentSwap`). Test builds before 2026-12-28 kept the state beside the
game folder; `restoreStatePath` still finds one there, and the next write moves it.

A game folder restore, and every Bukkit world restore, is swapped by a helper once the game is
done with its files. In a container, and under most service managers, every program stops with
the server's process, the helper too. So a server stays until the swap is done
(`staysForTheSwap`, `letHelperSwap`): a shutdown hook waits for the server thread to end and
for other mods' shutdown hooks (`awaitServerDone`), tells the helper to start, and waits for
it. On Windows, where a file the server has open cannot be moved, and in the game's client, the
helper waits for the process to exit instead. It tells by a file the game keeps locked until
its process ends (`holdGameLock`), since a launcher's sandbox may not let it look processes up.

A restore interrupted before its swap began (still prepared at the next start, with no helper
holding its lock: `helperGone`) is cancelled before any world opens
(`cancelUnswappedRestore`), as a swap cut short while it moved folders is undone. Swapped in
later, it would undo what was played since. The same goes for a helper that is still there but
has not noticed within a minute that the last run ended (`giveUpOnHelper`): the game starts
rather than wait for it. A swap that has begun is waited for however long it takes, since
no world may open half moved. The state's `prepared_at` tells a restore an
earlier run prepared from one this run will still swap in (`preparedByAnEarlierRun`; Bukkit's
`/reload` loads the plugin again).

### Singleplayer restores

A singleplayer restore runs without closing the game (`SingleplayerRestoreFlow`). From the
moment it starts, its screen covers the world (`coversWorld`), and the restore screen
(`RestoreScreen`, per family of Minecraft versions) shows `title`, `detail`, a bar from
`progress` and a Cancel button (`cancellable`, `cancel`) on every version: Fabric's own in
its `singleplayer-*` compat folders, the Mojang-name builds' in `mojang-compat/screen-*`
(by drawing API: 1.17-1.19.4, 1.20-1.20.1, 1.20.2-1.21.11, 26.x), Forge 1.15 and 1.16's in
`forge-1165/src/screen-*`, and the Forge 1.5.2-1.12.2 mods' own. A jar runs every version
in its range, so where a range crosses an API change (Fabric 1.19-1.19.4 and Forge
1.19-1.19.4 buttons, Fabric 1.20.2's background) the screen tries the newer call and falls
back to the older.

**The world stands still.** While a restore is prepared, its screen pauses the game, so the
world stands still under it (nothing done there meanwhile would be kept, and a player who
cannot act could be hurt). From 1.14 on the paused integrated server still runs the mod's
tasks. Before, it runs none of them (1.8.9-1.12.2's own task queue runs while paused, but
1.7.10 and older have none), so on Forge 1.5.2-1.12.2 `ServerHold` holds the server thread
as a server tick ends, once the screen is up: it runs the restore's tasks as they come and
nothing else (`ServerTaskQueue.runWhile`) until the restore ends, leaves the world, or the
game asks the server to stop; the screen pauses the game while it does
(`ServerHold.held`), so the player's own game stands still too. Only when nobody else has
joined the world (open to LAN, the game does not pause either). Held, the server's loop
falls behind and before 1.13 would run every tick it missed in one go: on 1.8.9-1.12.2 the
time of its last pass (`currentTime`) moves on with the hold, so none are missed; 1.7.10
and older keep that time in a local variable, so the time of its last "Can't keep up"
warning is moved back instead, and the loop runs 2 s of them at most.

**Leaving the world.** While the game waits for the integrated server to save and stop, it
draws one frame and nothing else: a restore's leave passes the game's own saving screen
saying "Restoring the world: saving it first (please wait)", from 1.14 on. Forge
1.7.10-1.12.2 draw that frame through the game's loading screen, so a
`RestoreLoadingScreen` takes its place meanwhile, showing the restore's title and line;
Forge 1.5.2-1.6.4 keep the game's. Before 1.13 the server's thread runs every tick it is
behind in one go and looks for the request to stop only between those runs, so a server
lagging in a large pack ran on for tens of seconds: on Forge 1.7.10-1.12.2 the restore
screen pauses the game once the leave is asked for (`doesGuiPauseGame`), and the paused
integrated server skips its ticks, ending that run at once. On 1.7.10 the leave then follows
(up to a second later); on 1.8.9-1.12.2 the game goes on again once the paused server has
run a task queued after its pause flag was set (it sets the flag, saves, then runs its
tasks; up to 10 s), and the leave is made from a running server (from a paused one, 1.10.2
sent a chunk packet after the world was left).

**The swap.** When a singleplayer restore closed the world, the swap and the start of the
next world run on a thread of their own (`DragonBackup-RestoreSwap`) and the shutdown hook
returns at once: the game draws nothing until the integrated server's thread has ended, so
the restore screen, with its line ("Putting the restored world in place", "(please wait)"
after 10 s), shows during the swap instead of the game's frozen saving screen. Nothing
opens the world before the swap has finished (`SingleplayerRestoreFlow.swapFinished`), and
the engine records each step of the swap, so a game closed meanwhile has it finished at the
next start ([java-engine.md](java-engine.md#restore-swaps-that-are-cut-short)). While
`coversWorld` says so, the client keeps the restore screen over the world, and takes it
away once the restore ends there.

## Threads

The game's server thread runs the adapter's hooks, the commands and the schedule, and the
mod keeps everything slow off it. Each slow part is a thread of its own, named
`DragonBackup-...`:

| Thread | What it does |
|---|---|
| `BackupTask`, `EnvironmentBackupTask`, `AllWorldBackupTask`, `RestoreTask` | One task at a time, and none while `StoreMove` runs (`BackupProcess.isOperationRunning`): a world backup, a game folder backup, a backup of every world under `saves/` (`/dragonbackup start all`), or a restore. Each copies, starts the engine and waits for it; the steps that must run on the server thread (the save, `save-off` and `save-on`, closing the world) are handed to it with `ServerPlatform.execute` and waited for. |
| `CopyOutputReader`, `OutputReader`, `RestoreOutputReader`, `EngineStderr` | Read the engine's and `cp`'s output while a task waits for them, so a full pipe never stops the process. |
| `Progress` | `ProgressTracker`: reads the progress file every second, for `/dragonbackup status` and the bar above the hotbar. |
| `SpaceWatch` | Stops a world copy that would leave less free space than the reserve. |
| `Cancel` | Gives a cancelled engine 10 s to end, then kills it. |
| `AfterBackup` | `MirrorSyncs`: `recompress-jars`, then `mod-mirror`, one store pair at a time, at the lowest priority. |
| `SpaceEstimate` | Estimates the space `/dragonbackup start all` may take, which reads every world's folder. |
| `List`, `Info`, `Note`, `RestoreCheck`, `ChunkRestoreCheck`, `ConfirmWait`, `PruneAllTask`, `PruneTempcopiesTask` | Commands that run the engine (`list --json`, a dry run before a restore, ...) answer from a thread of their own, and post their answer back through the server thread. |
| `StoreMove` | Moves the backups when `backupStore` changes; backups and restores wait for it. |
| `RestoreLockout` | Disconnects players without a level every second during a restore. |
| `RestoreSwap` | The swap after a singleplayer world closed ([above](#singleplayer-restores)), and the retries of a swap Windows refused. |
| `WorldOpenLock` | Tells the command-line tool which world is open, so that it does not restore into it ([worlds that are open](java-engine.md#worlds-that-are-open)). Taken in `BackupProcess.onServerStarted`, released in `onServerShutdownComplete` (on Bukkit, when the process ends). |
| `SaveKeepAlive`, `WatchdogKeepAlive` | Keep a watchdog from stopping the server during a long save ([Watchdogs](#watchdogs)). |
| `RegionForce` | Forces to the disk the region files a Bukkit 1.16-1.17 save wrote without `DSYNC`. |
| `Shutdown`, `StopRecompression`, `WorldRestoreShutdownHook` | Shutdown hooks: stop a running backup, kill a recompression (a group is replaced whole or not at all), start the restore helper once the game exits. |

The engine's own threads are in [java-engine.md](java-engine.md#threads); both, and how a
backup and a restore pass between them, are drawn in [code flows](code-flows.md).

## Chat

Every message is in [chat-messages.md](chat-messages.md). A new or changed one goes there too, or
`test_chat_messages.py` fails.

## Ending the process

The mod ends the Java process itself in two places only: the mod jar run as the engine's
command line (`java -jar <mod jar> ...`, `EmbeddedEngine.main`) exits with the engine's exit
status, and a restore swap that cannot be settled while the game runs stops the game at
once (`BackupProcess.settleAfterExit`, after starting a helper that settles it once the
game has exited). Forge (seen on 1.12.2) checks every mod class as it loads it and writes
"MOD HAS DIRECT REFERENCE System.exit() THIS IS NOT ALLOWED REROUTING TO FML!" to the log
for each such call, then routes the call through FML, whose security manager would refuse
it otherwise. Both calls are in `ProcessExit`, which the game loads only when one runs: the
exit never in game, and the halt only on that rare path, where FML's rerouting is what lets
it work. Elsewhere the adapters stop a server or close a client through the game
(`requestServerStop`, `requestClientExit`), except Forge 1.5.2 and 1.6.4, whose client exit
calls `System.exit`.

## The save before a backup

Before copying a world, each loader saves it completely and pauses saving
([mod-interface.md](mod-interface.md#backups), "Pause saving"). A full save ends, from 1.16,
by waiting on the server thread for every region file to be forced to the disk, which can
take seconds; where the loader allows, that force is left out and the wait for the writes
moved off the server thread (`UnforcedSave`; the server tests check the log line "without
the disk flush").

| Loader, versions | How the world is saved | The server thread waits for | Region files forced |
|---|---|---|---|
| Forge 1.5.2-1.12.2, Bukkit 1.8.8-1.13 | the game's full save (1.8: `save-all`, then its file IO thread) | the writes | never (before 1.15 none are) |
| Fabric and Forge 1.14-1.15, Bukkit 1.14-1.15 | the game's full save (Forge 1.15 has no Mixin) | the writes | no (1.14 never; 1.15 only when a file closes) |
| Fabric and Forge 1.16 | full save; mixins defer the storage wait (`unforced-v116`) and skip `RegionFileStorage.flush()` meanwhile | queued chunks only | left out |
| Fabric 1.17.0 | `save-v117`: the chunks' full save, then the entity loads its flush cannot finish completed by hand (a 1.17.0 bug) | the writes | yes (1.17.0's only wait forces) |
| Fabric 1.17.1+, Forge 1.17+, NeoForge | full save; a mixin turns `IOWorker.synchronize(true)` into `synchronize(false)`, waited for off the thread (`unforced-v117`) | queued chunks only | left out |
| Spigot 1.16-1.17 | `save-all flush`; open region files' channels wrapped to skip `force()` and write without `DSYNC` (`UnforcedRegionFiles`) | the writes, not the disk | left out (files first opened by the save excepted) |
| Spigot 1.18+ | chunks being worked on waited for and unloading ones saved (`VanillaStorage.settle`), save cooldowns cleared, `save-all`, each `IOWorker`'s `synchronize(false)` waited for off the thread (`VanillaStorage`) | queued chunks only | not asked |
| Paper 1.16.5-1.19.3 | `save-all flush` | the writes | no, unless Paper's `flush-regions-on-save` |
| Paper 1.19.4+, Purpur | `save-all`; off the thread, the chunks being unloaded (`PaperUnloads`), then Paper's storage thread (`paperStorageWait`) waited for | queued chunks only | not asked |

Without `flush`, the game's save skips two kinds of changed chunks: those it is still working on
(in recent versions, every chunk near one being generated, as when a player explores) and those it is
unloading. A full save waits for both, running the game's own tasks meanwhile. On Spigot 1.18+
`VanillaStorage.settle` does the same before `save-all`, with everything found by type; if a part
is not found, or the wait takes more than 60 s, the save is `save-all flush`.

Paper 1.19.4 and later write a chunk they are unloading themselves, outside any save, and wait for
it in none: other threads turn it into data first, and only then is it queued for the storage
thread. On a busy server that took longer than the save and the copy, and a chunk a player had
just left was missing from the backup (the next one had it). `PaperUnloads` notes, right after the
save, the chunks whose holder (`NewChunkHolder`) still names such work, and the backup waits on its
own thread until each is queued, 30 s at most.

Dedicated servers open region files for synchronous writes (`sync-chunk-writes`, on by
default), so where the server thread waits for the writes, each write already waits for
the disk. On Spigot 1.16-1.17, where it waits for them, the save's writes go through a
second channel on each region file opened without `DSYNC`: with it, a fresh server's save
of about 900 chunks on a hard disk took longer than Spigot's 60 s watchdog, which stopped
the server. Those region files are forced to the disk on a thread of their own right after
the save (the server thread does not wait), so what the server's setting asks of them holds
again within seconds: the same disk writes `DSYNC` made, done later.

### Watchdogs

On Bukkit servers the save before a backup also tells Spigot's watchdog (Paper's is the
same class) every 5 s that the server thread is working (`WatchdogKeepAlive`, through
`WatchdogThread.tick()`), for at most 10 minutes, so a large save on a slow disk is not
stopped halfway; a save that hangs still is. Vanilla's own watchdog (`max-tick-time`, from
1.8, on Fabric, Forge and NeoForge dedicated servers; Spigot starts its own instead) is kept
quiet the same way (`SaveKeepAlive`): it compares the time with a time the server thread
sets as it ticks, and during the save it is shown that time as the save began plus the time
the save has taken, through a mixin on its call on Fabric 1.14-1.17 (`watchdog-v114`,
`watchdog-v117`: Yarn renamed the call), and on Forge dedicated servers (no Mixin) by
setting that field every second: the next tick time on 1.14-1.15 (`field_211151_aa`), the
time of the tick under way on 1.8.9-1.12.2 (`currentTime`, `field_175591_ab`), whose save
writes every chunk and waits for the file IO thread on the server thread. Forge 1.7.10 and
older have no such watchdog. Only elapsed time is added, never a clock read by the mod: the
game's clock is `System.nanoTime()` on a dedicated server but GLFW's timer, from zero, on a
1.15 client, and a next tick time from the wrong clock left the integrated server waiting
days for its next tick. The integrated server has no watchdog, so its field is left alone.
Later versions wait for the writes off the server thread. `tests/server/test_watchdog.py`
gives the watchdog 3 s (Spigot 10 s) and makes the save 12 s (25 s) longer;
`SaveKeepAliveTest` checks the field on a clock of its own.

## World folders

The world folder always comes from the server (`ServerPlatform.worldRoot`), never from a
folder name such as `world/`, because `level-name` can be anything (and Bukkit's world
container can be moved with `--world-container`).

Before Minecraft 26.1, Bukkit keeps each dimension in its own folder (`<level-name>`,
`<level-name>_nether`, `<level-name>_the_end`), and plugins such as Multiverse add more.
From 26.1 every dimension is in `<save>/dimensions/minecraft/<name>`, and Bukkit reports that
dimension folder as the world's folder. Paper has all of them in one save folder; Spigot still
gives each its own (`<level-name>_nether/dimensions/minecraft/the_nether`). The Bukkit adapter takes
each world from `Bukkit.getWorlds()` and uses the save folder holding it (the nearest
folder with a `level.dat`): the first world's is `worldRoot`, every other distinct one is
an `additionalWorldRoots` entry. When there is more than one, the mod:

1. copies every folder into one temporary bundle, `worlds/<folder name>/...`;
2. runs `mod-backup --additional-world-path <folder> ...` on the bundle, so all folders
   become one snapshot (and one store, named after the main world);
3. on restore, puts each folder of the snapshot back next to the main world.

Game folder snapshots leave out every loaded world folder plus any folder in the world
container with a `level.dat` (worlds a plugin has not loaded yet).

## Loaders

Each jar declares the range of Minecraft versions it accepts (`minecraft_range` in the CI
matrix) and the tests run it at both ends of the range (`tested_versions`); the NeoForge and
Forge jars do the same with a Maven range and the oldest loader build tested
(`loader_min`).

Minecraft 26.1 and later ship without obfuscation, so there are no Yarn names for them: the
Fabric mod builds those versions from `src/unobf` (Mojang names, first converted from
`src/main` with Loom's `migrateMappings`) with the non-remapping `net.fabricmc.fabric-loom`
plugin. The NeoForge and Forge 1.17+ mods use Mojang names for every version. All three
take their version-specific calls from `mojang-compat/`, chosen per version in their
`build.gradle`.

From 26.4 the game stops while starting if a command's requirement is a plain predicate. It
now also asks for the requirement without a command source, for the commands it offers a
player and while it reads data pack functions. `PermissionCompat.requirement` wraps
`DragonBackupCommands.canUse` in what each loader accepts (`permission-v264-fabric`,
`-neoforge` and `-forge`). Forge has only the game's own kind, which is told the permissions of whoever is asking,
not who it is, and NeoForge's own kind is missing from its builds for 26.4 itself. There
`OpLevelRequirement` is that kind, and a mixin (`PermissionProviderCheckMixin`) has it asked about
the player first, where the game knows them: when it lists the commands to offer a player. Where it
does not know them (when it parses a command someone ran), and if the mixin cannot be applied or
its code fails, `/dragonbackup` goes by op level, and is open to everyone once
`dragonbackup-ops.json` gives anyone a level (`DragonBackupPermissions.offered`). On every loader
`execute` checks the level again, so nobody can use the command without a level either way. If Forge
adds a kind that says who is asking, use it, and keep this for its earlier builds. The
command's argument and its completions must also be the game's own kinds from 26.4
(`ArgumentCompat`), not Brigadier's.

### Fabric

Fabric compiles one jar per Minecraft version from the same sources. Each version names its Loom
(`loom_version`): 26.4 needs Loom 1.19, whose Gradle (9.8) builds the earlier versions with their
older Loom as well. Calls whose names or
signatures changed live in `fabric-mod/src/compat/<feature>-<variant>/`, and
`fabric-mod/build.gradle` picks one variant per feature by version. Calls are direct, so
Loom remaps them; reflection by Yarn name does not work in production, where names are
intermediary. Two mixins carry the hooks: one at the end of `MinecraftServer.shutdown()`
(`MinecraftServerMixin`), where deferred restore swaps run, and one on the client tick
(`MinecraftClientMixin`), which drives singleplayer restores. The others leave the disk
flush out of the save and keep the watchdog quiet ([above](#the-save-before-a-backup)).

One variant works around a Minecraft bug: on 1.17 a flush save never finishes (the entity
storage waits for chunk loads that complete on the server thread it blocks; fixed in
1.17.1), so `save-v117` saves without flush there, completes the loads by running their
server tasks itself, saves the chunks they loaded and waits for the writes. Its private
storage fields and the one method 1.17.1 changed are found by type and shape.

### NeoForge

`neoforge-mod/` builds with ModDevGradle, per version with `-Pminecraft_version`,
`-Pneo_version` and `-Pjava_release` (the versions are in the CI matrix), plus
`-Pminecraft_range` and `-Ploader_min` for the versions each jar accepts. Before NeoForge
20.5 a tick was one `TickEvent` with a phase rather than an event per phase, so tick
listeners are registered through `NeoForgeTicks` (`src/ticks-v202`, `src/ticks-v205`). The
metadata file was also `META-INF/mods.toml`, with required dependencies marked
`mandatory = true`; the build renames and rewrites `neoforge.mods.toml` for those versions
and adds a `pack.mcmeta`, without which NeoForge 20.3's first builds stop the client at a
warning screen. 1.20.2 is not built: ModDevGradle cannot set up NeoForge 20.2.

It needs no mixins: NeoForge's `ServerStoppedEvent` fires after
`MinecraftServer.stopServer()` has saved and closed every world, which is where a deferred
restore swaps the world folder, and `ClientTickEvent.Post` drives singleplayer restores.
NeoForge's own API changed between 21.x and 26.x in one place the mod uses
(`FMLEnvironment.dist` became `getDist()`), which `NeoForgeServerPlatform.runningOnClient`
looks up reflectively; that is safe because NeoForge's classes are never renamed.

### Forge 1.20.2 and later

ModDevGradle's Forge plugin stops at 1.20.1, so `forge-1202/` builds `forge-modern/`'s code
for Forge 1.20.2-1.21.10 with ForgeGradle 6, and `forge-12111/` for 1.21.11 and 26.x with
ForgeGradle 7 (Gradle 9), which those versions need. They pick the `mojang-compat` variants
as the NeoForge mod does (1.20.2 has its own `singleplayer-v1202`: it leaves a world as
1.20.3 does but opens one as 1.19 does). Forge runs on Mojang's names from 1.20.6, so only
the 1.20.2 and 1.20.4 jars are reobfuscated. Forge 56 (1.21.6) gave every event its own bus
and split tick events by phase: those builds take `ForgeServerEvents` and `ForgeTicks` from
`forge-1202/src/events-v1216` and `src/ticks-v1216` (the earlier `ForgeTicks` is
`forge-modern/src/ticks-v115`). On Forge 26, `ModList`'s lookups became static, which
`DragonBackupForge.version` handles reflectively. Jars: 1.20.2; 1.20.4 (1.20.3-1.20.4);
1.21.1 (1.20.6-1.21.5); 1.21.10 (1.21.6-1.21.10); 1.21.11; 26.1.2 (26.1-26.1.2); 26.3
(26.2-26.3); 26.4.1 (26.4-26.4.1). Both projects also build the singleplayer test autopilot.

### Forge 1.17.1-1.20.1

`forge-modern/` is the NeoForge mod's structure on Forge's API (the event classes moved
from `net.neoforged` to `net.minecraftforge`, and ticks are `TickEvent` with a phase). It
builds with ModDevGradle's Forge plugin (`net.neoforged.moddev.legacyforge`), which
compiles against Mojang names and reobfuscates the jar to Forge's runtime (SRG) names;
`packageJar` ships that reobfuscated jar. Minecraft 1.20.1 opens and leaves worlds with the
older calls in `mojang-compat/singleplayer-v119`; 1.19.x also takes `chat-v119`
(`sendSuccess` takes the message itself rather than a supplier), and 1.18.x `chat-v118` and
`singleplayer-v118` (chat components before `Component.literal`, `loadLevel` to open a
world). `mods.toml` requires the FML language provider of the oldest Forge version the jar
accepts (38, 41, 46). Forge's runtime (SRG) names of the members the mod calls are the same
across each jar's range, so the 1.18.2 jar runs on 1.18-1.18.2, the 1.19.2 jar on
1.19-1.19.4 and the 1.20.1 jar on 1.20-1.20.1 (the 1.16.5 jar on 1.16.1-1.16.5); other
Forge versions need their own builds first. Forge's server lifecycle events moved twice
(Forge 37 still had FML's, Forge 38 renamed them), so those few calls live in
`ForgeServerEvents` (`src/events-v117` and `src/events-v118` here, Forge 36's in
`forge-1165`); 1.17.1 takes the 1.18 compat variants.

### Forge 1.14.4-1.16.5

ModDevGradle cannot set up Minecraft before 1.17, so `forge-1165/` builds `forge-modern/`'s
code (with the 1.18 compat variants) with ForgeGradle 6. Forge's "official" mappings for
1.16.5 use Mojang's names for methods and fields but keep MCP's class names
(`CommandSource`, `ServerPlayerEntity`, `ServerWorld`, `StringTextComponent`, ...), so the
build compiles a copy of those sources with a fixed table of class references renamed
(`renameClassesFor116` in `forge-1165/build.gradle`). The same project builds the
singleplayer test autopilot from `test-mods/autopilot-forge-modern` (`autopilotJar`).

With `-Pminecraft_version=1.15.2` it builds the 1.15.2 jar (which also runs on 1.14.4):
1.15's chat, world folder and singleplayer calls come from `src/compat-v115` (written in
Forge's names, so not renamed), and Forge 31 registers commands as the server starts
(`src/events-v115`) instead of through `RegisterCommandsEvent`.

### Forge 1.8.9-1.12.2

`forge-1122/` is the 1.7.10 adapter ported to 1.12.2: FML moved from `cpw.mods.fml` to
`net.minecraftforge.fml`, chat components became `net.minecraft.util.text`, commands take
the server as an argument, and `/save-off` sets `WorldServer.disableLevelSaving`. Both
build with RetroFuturaGradle (MCP `stable_12` and `stable_39` names, reobfuscated in the
jar). On Apple Silicon the test clients for 1.12.2 and older run under Rosetta (LWJGL 2 has
no arm64 natives).

RetroFuturaGradle supports only 1.7.10 and 1.12.2, so `forge-1102/` builds `forge-1122/`'s
sources for 1.10.2 and 1.8.9 with Unimined (MCP `stable_29` and `stable_22`). The calls MCP
names differently, the accepted Minecraft version and Forge's mod id (`Forge` before 1.12)
are in `VersionCalls` (`src/calls-v1122` in `forge-1122`, `src/calls-v1102` and
`src/calls-v189` here), and the client's in `ClientCalls`. For 1.8.9, whose chat classes and
some members still had their older names, the build compiles a copy of the sources with a
fixed table of names replaced (`renameFor189`), and 1.8.9's command API has its own
`BackupCommand` (`src/command-v189`).

### Forge 1.5.2 and 1.6.4

No maintained Gradle plugin supports these versions, so `forge-legacy/buildSrc` does the
classic steps itself:

1. Download the vanilla client jar (Mojang) and Forge's universal and source archives
   (Forge's Maven), checking SHA-1s.
2. Remap Minecraft and Forge from obfuscated to MCP names with the mappings in Forge's
   source archive (`joined.srg`, `packages.csv`, `methods.csv`, `fields.csv`).
3. Compile `mod-common` and the adapter against the result.
4. Remap the compiled mod to the SRG names FML uses at run time (SpecialSource), and write
   Java 7 class files.

```bash
cd forge-legacy && ./gradlew build                      # 1.6.4
cd forge-legacy && ./gradlew build -Pmc_version=1.5.2
```

These versions have no server tick events, so the adapter uses FML's `ITickHandler`
(`LegacyMod`), and chat is a `ChatMessageComponent` (1.6.4) or a plain string (1.5.2,
`Chat`).

### Bukkit (Spigot, Paper)

`bukkit-plugin/` compiles against the 1.8.8 Spigot API and uses only calls that exist in
every later version. Differences from the mods:

- **Saving.** The plugin runs the console commands an administrator would: `save-all
  flush` (waits for chunk writes; `World.save()` does not on recent servers), `save-off`,
  then `save-on` after the copy. On 1.8, `save-all flush` never returns, so it runs
  `save-all` and waits for Minecraft's file IO thread instead. On Paper 1.19.4+ (and
  servers built on it) it runs `save-all`, which there saves every chunk, and the backup
  waits for Paper's storage threads off the server thread, without forcing the region files
  to the disk (Paper's own classes, found by name: 26.x's `MoonriseRegionFileIO.flush`,
  `RegionFileIOThread.flush` before). On Spigot 1.18+, whose chunk storage is Minecraft's
  own, `VanillaStorage` finds it by type from `CraftWorld.getHandle()` (Spigot renames
  members), breadth first: each `IOWorker` (chunks, entities, points of interest) and its
  one `(boolean)` method, `synchronize`, whose `false` wait the backup takes, after clearing
  the chunk map's one `Long2LongMap`, the 10 s cooldown within which a save without flush
  skips a chunk (without it the server test's backup lost its change). `save-all flush`
  stays where any of it is missing, on Spigot 1.16 (its wait always forces) and 1.17 (a
  save without flush left out the test's chunk entirely: it skips chunks whose save is not
  ready at once), and on Paper before 1.19.4 (chunks are serialized on other threads before
  its `PaperFileIOThread` writes them, so waiting for that thread is not enough; seen on
  1.16.5-1.18.2). On Spigot 1.16-1.17 `UnforcedRegionFiles` then replaces each open region
  file's `FileChannel` (RegionFile's one such field, found through the region file caches'
  maps) with an `UnforcedChannel`, which passes every call on and skips `force()` while that
  save runs; given the region file's path (its cache's folder and map key, checked against
  the open file's size), it also writes through a channel without `DSYNC` meanwhile, opened
  when first needed and closed with the region file (the log line counts both). Paper
  before 1.19.4 forces no region file on a save by default (its `flush-regions-on-save`
  option; seen on 1.16.5-1.18.2: wrapped files, no force called), so it is left as it is.
- **Data files.** From 1.21.2, `save-all` without `flush` leaves writing the files in `data/`
  (maps, the scoreboard, raids) to other threads. `DataWrites` finds the last such write by
  type (Minecraft's `DimensionDataStorage` keeps it in its one `CompletableFuture`), and the
  backup waits for it before it copies.
- **World time.** Schedules count the ticks a world has run: `World.getGameTime` where the
  server has it, else Minecraft's own `World.getTime`. Bukkit's `getFullTime` is the time of
  day, which stands still with the game rule `doDaylightCycle` off and jumps with `/time set`.
- **Restores.** Bukkit disables plugins before it saves the worlds, so a world restore
  cannot be swapped in during `onDisable`. The plugin registers a JVM shutdown hook that
  starts the engine's restore helper (`swapAtExit`) and, except on Windows, waits until it has
  swapped the folders (above).
- **Files.** Settings and rules live in the plugin's data folder, `plugins/DragonBackup/`
  (`DragonBackupConfig.setModDirectory`).
