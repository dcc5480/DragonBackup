# Testing

Testing runs in layers, from fast checks that run on every push to real Minecraft servers. Automated layers should catch data-integrity problems before anything is tested by hand in game.

## 1. Python suite (every push, ~10 s)

```bash
python -m pip install -r requirements-dev.txt
python -m pytest
```

`pytest.ini` selects `tests/ci/` plus the self-contained legacy unit tests. CI runs this on Linux, Windows and macOS (`python-tests` job in `.github/workflows/build.yml`).

`tests/ci/` covers:

- **NBT fidelity** (`test_nbt.py`): parse → serialize is byte-identical for every corpus chunk and NBT file; tag types, key order, empty-list types, modified UTF-8 and float bit patterns.
- **Block storage codec** (`test_codec.py`): palette packing matches a reference implementation for every bit width; packing follows `DataVersion` (continuous before 1.16, padded from 1.16).
- **Diff engine** (`test_diff.py`): real chunk pairs from consecutive snapshots, diffs between unrelated chunks (worst case), and targeted edge cases (type changes, key reordering, `-0.0`, NBT file containers).
- **End to end** (`test_end_to_end.py`): builds two world versions from the corpus, backs both up through the CLI, restores each snapshot and requires a byte-exact match, validates, and checks that `verify --deep` catches a corrupted store.

### The fixture corpus

`tests/fixtures/corpus/<version>/` holds about 1.4 MB of real chunks, chunk pairs and NBT files, extracted from the throwaway `Sample Worlds/Tests/*` worlds by:

```bash
python3 tools/build_test_corpus.py
```

Add a version by adding its sample world(s) to `SOURCES` in that script. Only use throwaway worlds: the corpus is committed to git.

## 2. Headless server tests (on demand)

```bash
MCBACKUP_SERVER_TESTS=1 python -m pytest tests/server -v
```

`tools/harness/` downloads and caches (in `~/.cache/mcbackup-harness`, or `$MCBACKUP_HARNESS_CACHE`) everything a server needs: the vanilla server jar from Mojang's version manifest, the Fabric server launcher, Fabric API from Fabric's Maven, and a matching JDK (a local one if available, otherwise from Adoptium). It builds the mod for the target version, starts a real dedicated server with RCON, and asserts on the world files directly (`harness/world.py`).

`tests/server/test_fabric_server.py` makes changes without saving, runs `/mcbackup start`, changes the world again, stops the server, restores the snapshot, and checks that the restored world has exactly the pre-backup state (block, entity rotation and its tag type, time of day). This checks that the mod really flushed the world before copying it, which is the class of bug behind stale 1.14.1 restores.

Add a version by adding it to `FABRIC_TARGETS` (Minecraft version → Fabric API build).

## 3. Manual testing in game

Singleplayer-only behavior (integrated server shutdown, chat delivery, pause, cheats/hardcore permissions) still needs a client. Automated coverage for these is planned (a scripted client mode); until then, test them by hand after layers 1 and 2 pass.

## Tools for manual checks

| Tool | Purpose |
|------|---------|
| `tools/compare_worlds.py A B` | Compare two worlds at the level restores guarantee (chunk NBT, timestamp tables, file bytes). |
| `tools/bench.py` | Backup/validate/restore timing and store size on the sample series; `--compare OLD NEW` prints a before/after table. Run it before and after changes to the engine. |
| `tools/build_fabric_matrix.py [versions]` | Compile or build the Fabric mod for any entries of the CI matrix. |
| `python -m mcbackup verify all --deep` | Rebuild every stored version and check its content hash. |
