# Dragon Backup for Fabric

The Fabric adapter of Dragon Backup: it connects the shared mod code (`../mod-common`) to
Fabric and Minecraft. The backup engine (`../core`) is embedded in the jar and runs as a
separate Java process.

- Installing and using the mod: [docs/install.md](../docs/install.md) and
  [docs/guide.md](../docs/guide.md).
- How the adapters are built and what they do:
  [docs/mod-architecture.md](../docs/mod-architecture.md#fabric).

## Building

```bash
./gradlew build                                                # Minecraft 1.20.1
python3 ../tools/build_fabric_matrix.py --task build 1.21.11   # any version in the CI matrix
```

One jar per build target in the Fabric matrix of `.github/workflows/build.yml`; each
accepts the Minecraft versions in its `minecraft_range` ([docs/versions.md](../docs/versions.md)).
More in [docs/building.md](../docs/building.md).

## Source layout

- `src/main/java`: the entry points (`DragonBackupMod`, `DragonBackupServerMod`), the
  command registration, the server platform and the mixins, in Yarn names (up to 1.21.11).
- `src/unobf/java`: the same in Mojang names, for 26.1 and later.
- `src/compat/<feature>-<variant>`: calls that changed between Minecraft versions;
  `build.gradle` compiles one variant per feature, chosen by Minecraft version.

## License

MIT.
