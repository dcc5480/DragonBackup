# DragonBackup Fabric Mod

Fabric version of DragonBackup: world backups with chunk-level deduplication and byte-exact
restores, for dedicated servers and singleplayer. The backup engine (`core/`) is embedded
in the jar and runs as a separate Java process, so no other software is needed.

- Installation, commands and configuration: [docs/install.md](../docs/install.md)
- How the mod drives the engine: [docs/mod-interface.md](../docs/mod-interface.md)

## Building

```bash
./gradlew build                                           # Minecraft 1.20.1
python3 ../tools/build_fabric_matrix.py --task build 1.21.11   # any version in the CI matrix
```

One jar per build target: 1.14.1, 1.14.4, 1.16.5, 1.17.1, 1.18.2, 1.19.4, 1.20.1, 1.20.4,
1.21.1, 1.21.5, 1.21.10, 1.21.11, 26.1.2 and 26.3. Each accepts the range of Minecraft
versions in its `minecraft_range` (see `.github/workflows/build.yml`).

## Source layout

- `src/main/java`: the mod. `BackupProcess` runs backups and restores; `DragonBackupCommands`
  holds the `/dragonbackup` command tree; `EmbeddedEngine` extracts and runs the engine.
- `src/main/java/.../mixin`: two injections. One at the end of `MinecraftServer.shutdown()`,
  where deferred restore swaps run. One on the client tick, which drives singleplayer
  restores (leave to the title screen, reopen the world).
- `src/compat/<feature>-<variant>`: version-specific API calls. `build.gradle` compiles one
  variant per feature, chosen by Minecraft version.

## License

MIT.
