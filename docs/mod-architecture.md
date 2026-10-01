# Mod architecture

The mods for different loaders and Minecraft versions share almost all of their code.

| Directory | What it is | Minecraft dependency |
|---|---|---|
| `core/` | The backup engine and its command-line interface. Built as `mcbackup-cli.jar` and embedded in every mod jar. | none |
| `mod-common/` | Everything the mods do: backup and restore tasks, the engine process, deferred restore swaps, notifications, the `/mcbackup` command, the schedule, configuration. | none (Gson only) |
| `fabric-mod/` | Fabric adapter, one jar per Minecraft version (1.14–1.21). | Fabric, Yarn names |
| `forge-mod/` | Forge 1.7.10 adapter. | Forge, MCP names |
| `forge-legacy/` | Forge 1.6.4 and 1.5.2 adapter (one project, built per version). | Forge, MCP names |

`mod-common` is compiled into each mod as an extra source directory
(`sourceSets.main.java.srcDir '../mod-common/src/main/java'`), so it has no build of its
own and targets Java 8. It must not reference Minecraft or loader classes. Check this
by compiling it on its own:

```bash
javac --release 8 -d /tmp/common -cp gson-2.2.4.jar $(find mod-common/src -name '*.java')
```

Use Gson 2.2.4 (bundled with 1.7.10) for that check: newer Gson methods such as
`JsonArray.add(String)` do not exist on old versions. Minecraft 1.6.4 bundles Gson 2.2.2;
1.5.2 has none, so its mod jar carries Gson 2.2.4 renamed to
`com.example.mcbackup.shadow.gson`.

**No interface default or static methods.** Forge 1.5.2 and 1.6.4 read every mod class with
ASM 4, which rejects Java 8 class files, so `forge-legacy` rewrites the compiled classes
as Java 7 class files. Lambdas survive that (Java 7 class files may use invokedynamic, and
these servers run on Java 8), but interface methods with bodies do not; the build fails
if one appears.

## Building for Forge 1.5.2 and 1.6.4

No maintained Gradle plugin supports these versions, so `forge-legacy/buildSrc` does
the classic steps itself:

1. Download the vanilla client jar (Mojang) and Forge's universal and source archives
   (Forge's Maven), checking SHA-1s.
2. Remap Minecraft and Forge from obfuscated to MCP names with the mappings in Forge's
   source archive (`joined.srg`, `packages.csv`, `methods.csv`, `fields.csv`).
3. Compile `mod-common` and the adapter against the result.
4. Remap the compiled mod to the SRG names FML uses at run time (SpecialSource), and
   write Java 7 class files.

```bash
cd forge-legacy && ./gradlew build                      # 1.6.4
cd forge-legacy && ./gradlew build -Pmc_version=1.5.2
```

These versions have no server tick events, so the adapter uses FML's `ITickHandler`, and
chat is a `ChatMessageComponent` (1.6.4) or a plain string (1.5.2).

## The platform interface

A loader adapter implements two small interfaces from `mod-common/.../platform`:

- **`ServerPlatform`**, one per running server:
  - where the world and game directories are;
  - singleplayer or dedicated, and whether this is a client;
  - running a task on the server thread;
  - chat to players or operators;
  - `/save-all flush` + `/save-off`, and `/save-on`;
  - world time;
  - stopping the server, closing the client, or leaving to the title screen.
- **`CommandSender`**, for whoever ran `/mcbackup`: send a message, operator check, name.

The adapter also:

1. installs a log sink (`Log.setSink`) and the config directory (`McBackupConfig.setConfigDirectory`) at startup;
2. registers `/mcbackup` and passes the argument words to `McBackupCommands.execute`
   (tab completion: `McBackupCommands.complete`);
3. calls `BackupScheduler.onServerTick` every server tick;
4. calls `BackupProcess.onServerStarted` when a server has started, and
   `BackupProcess.onServerShutdownComplete` once it has saved and closed its worlds.
   Deferred restore swaps run there. The hook must fire after the worlds are closed: Fabric
   uses a mixin at the end of `MinecraftServer.shutdown()`, Forge `FMLServerStoppedEvent`;
5. on clients, calls `SingleplayerRestoreFlow.takeLeaveRequest` and `takeWorldToReopen`
   every client tick, and performs "Save and Quit to Title" and "open world".

Minecraft versions without a server-thread executor (1.7.10 and older) queue tasks in a
`ServerTaskQueue` and run them from the server tick.

### Version differences within a loader

Fabric compiles one jar per Minecraft version from the same sources. Calls whose names or
signatures changed live in `fabric-mod/src/compat/<feature>-<variant>/`, and
`fabric-mod/build.gradle` picks one variant per feature by version. Calls are direct, so
Loom remaps them. Reflection by Yarn name does not work in production, where names are
intermediary.

## World folders

The world folder always comes from the server (`ServerPlatform.worldRoot`), never from a
folder name such as `world/`, because `level-name` can be anything. Servers that split one
world across several folders (Bukkit: `<level-name>_nether`, plugin-created worlds) will
report the others through `additionalWorldRoots`. The engine already stores several roots
together as one snapshot (`mod-backup --additional-world-path`); the Bukkit adapter is
the first platform that needs it.
