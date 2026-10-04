# Minecraft Mod ↔ Backup Process Interface Specification

## Overview

This document defines the contract between the Fabric/Forge server-side mod and the external Python backup process. The interface is subprocess-based with JSON-formatted IPC messages for extensibility.

## Lifecycle States

```
┌────────────────┐
│ Backup Trigger │ (/command or scheduler)
└────────────────┘
        │
        ▼
┌────────────────────┐
│ Save-Off Complete  │ (world writes paused)
└────────────────────┘
        │
        ▼
┌─────────────────────────────┐
│ Temp World Copy Complete    │ (full snapshot in temp location)
└─────────────────────────────┘
        │
        ▼
┌──────────────────────────────────┐
│ External Backup Process (Python) │ (operates on copy)
│ - Run inference/backup           │
│ - Run validation (--validate)    │
│ - Clean up copy if success       │
│ - Keep copy if validation fails  │
└──────────────────────────────────┘
        │
        ▼
┌────────────────────┐
│ Save-On Ready      │ (world writes resume)
└────────────────────┘
        │
        ▼
┌──────────────────────────────────┐
│ Notify Players/Ops of Status     │ (success or failure reason)
└──────────────────────────────────┘
```

**Key Change**: Temp world copy is created **after** save-off, allowing /save-on to be applied while the backup runs on the copy. This minimizes world downtime.

---

## Command-Line Interface

### Backup Invocation

```bash
python -m dragonbackup mod-backup \
  --world-path /path/to/world \
  --store-path /path/to/backup/store \
  --restore-path /path/to/temp/copy \     # The temp world copy to backup from
  --validate \                            # Always validate after backup
  --world-name "MyWorld" \
  --notify-failure-path /path/to/notify  # File to write on validation failure
  --verbose
```

### Environment-Only Backup Invocation

```bash
python -m dragonbackup mod-backup-environment \
  --environment-path /path/to/minecraft-root \
  --store-path /path/to/backup/store/_environments/MyInstance \
  --validate \
  --environment-name "MyInstance" \
  --notify-failure-path /path/to/notify \
  --verbose
```

### Arguments

| Argument | Type | Required | Description |
|----------|------|----------|-------------|
| `--world-path` | path | Yes | Path to the source Minecraft world directory |
| `--store-path` | path | Yes | Path to the backup store (SQLite database) |
| `--restore-path` | path | No | Path to the temporary world copy. If provided, backup from this copy instead of world-path. Used after /save-on to avoid backup delays. |
| `--validate` | flag | Yes (default) | Run validation after backup. Backup fails if validation fails. |
| `--validate-only` | flag | No | Skip backup, run validation only on most recent snapshot |
| `--world-name` | string | No | Human-readable world name (default: directory name) |
| `--notify-failure-path` | path | No | If provided and validation fails, write JSON failure details to this file for mod to read and display to players |
| `--verbose` | flag | No | Enable verbose logging |
| `--diff-chain` | {jump,linear} | No | Diff chain mode (default: jump) |
| `--diff-threshold` | float | No | Diff efficiency threshold (default: 0.5) |

### Exit Codes

| Code | Meaning | Mod Action |
|------|---------|-----------|
| 0 | Success | Cleanup temp copy, apply /save-on, notify success |
| 1 | Backup failed (pre-validation) | Keep temp copy, apply /save-on, notify error; **keep copy for troubleshooting** |
| 2 | Validation failed | Keep temp copy, apply /save-on, notify validation failure; **write failure JSON to notify file** |
| Other | System error | Keep temp copy, log error, apply /save-on, notify critical error |

The same exit code meanings apply to `mod-backup-environment`, except there is no world temp copy involved.

### Stdout/Stderr

All logging goes to stderr (JSON lines optional in future; for now, human-readable).

Mod may:
- Suppress stderr if verbosity is low
- Forward stderr to admin chat if verbosity is high
- Log stderr to a server-side file

---

## Failure Notification Format

When `--notify-failure-path` is provided and validation fails (exit code 2), the backup process writes a JSON file to that path:

```json
{
  "status": "validation_failed",
  "timestamp": "2026-03-30T12:34:56Z",
  "reason": "Backup validation failed: 42 chunks have different biome data",
  "store_path": "/path/to/backup/store",
  "latest_snapshot_version": 15,
  "temp_copy_path": "/path/to/temp/copy",
  "keep_for_troubleshooting": true,
  "next_steps": "Administrator should inspect /path/to/temp/copy against the live world to understand the discrepancy."
}
```

**Mod Behavior:**
- If file exists and is readable, parse it and display user-friendly message to ops
- If file exists with `keep_for_troubleshooting: true`, DO NOT delete the temp copy
- Log the path of the temp copy so admins know where to find it for debugging

---

## World Copy Protocol

### Mod-Side (Before Spawning Python Process)

1. **Save-Off**: `/save-off` (pause chunk writes, flush to disk)
2. **Wait**: Check `save-off` is acknowledged (usually instant on modern servers)
3. **Copy**: Use world save mechanism or tar/cp to create temp copy in `--restore-path`
   - Temp path suggestion: `/tmp/dragonbackup_<timestamp>_<random>` or configured location
   - Must include: `level.dat`, all region files, `level.dat_old`, `playerdata/`, `data/`, `poi/`, etc.
   - Exclude: `session.lock`, `.lock` files, client-side only data
4. **Report Copy Complete**: Return control to async task
5. **Apply Save-On**: `/save-on` (resume chunk writes; world is live again)
6. **Spawn Process**: Execute Python backup with `--restore-path /tmp/dragonbackup_xxx/`
7. **Monitor**: Wait for process to exit
8. **Handle Exit Code**: 
   - Code 0: Delete temp copy, post success message
   - Code 2: Parse notify file, keep temp copy, post detailed error with troubleshooting path
   - Code 1 or other: Post generic error, keep temp copy

## Environment Backup Protocol

For `/dragonbackup start environment`, the mod does not pause world saving and does not create a world snapshot. Instead it:

1. Resolves the current game root and environment store.
2. Spawns `python -m dragonbackup mod-backup-environment ...`.
3. Lets the Python side create a filtered environment copy when needed.
4. Waits for completion and reports the environment snapshot result.

This complements `/dragonbackup restore environment <snapshot>` and uses the same environment store layout.

## Environment Restore Safety Protocol

Environment restores are intentionally more conservative than world-only restores.

1. Create a pre-restore backup of the current world.
2. If `backupAllWorldsBeforeEnvironmentRestore` is enabled, create separate world-only backups for every other valid world under `saves/`.
3. Prepare the restored environment tree.
4. Write deferred restore state.
5. Exit Minecraft/server.
6. Run `python -m dragonbackup complete-restore-swap` after process exit to finish the swap safely.

The mod help text for this flow is paged through `/dragonbackup restore help <page>` and the restore confirmation window is 10 minutes.

---

## Mod Configuration (YAML/TOML)

```yaml
# config/dragonbackup.yaml (or in mod config)
mod:
  backup:
    # Command to trigger manual backups
    enabled: true
    
    # World/store paths
    world_path: "/absolute/path/to/world"
    backup_store: "/absolute/path/to/backup/store"
    temp_copy_base: "/tmp"  # Base directory for temp copies
    
    # Backup options
    validate: true          # Always validate (new requirement)
    diff_chain: "jump"      # or "linear"
    verbose: false
    
    # Notification
    # notify_channel: "inline"  # "inline" (in-game chat), "rcon", "log", "discord" (future)
    notify_ops_only: false  # If true, only show errors to ops (not all players)
    
  scheduler:
    # (Slice B, future)
    enabled: false
    interval_minutes: 120
    # retention: ...
```

---

## Example Workflow Trace

### Scenario: Manual Backup Triggered
```
[12:34:00] Player: /dragonbackup start
[12:34:00] Mod: Running /save-off
[12:34:01] Mod: World save paused
[12:34:01] Mod: Creating temp copy to /tmp/dragonbackup_20260330_abc123...
[12:34:12] Mod: Temp copy complete (10 seconds)
[12:34:12] Mod: Running /save-on (world is live again)
[12:34:13] Mod: Spawning backup process...
   → python -m dragonbackup mod-backup \
       --world-path /abs/world \
       --store-path /abs/store \
       --restore-path /tmp/dragonbackup_20260330_abc123 \
       --validate \
       --world-name "MyWorld" \
       --notify-failure-path /tmp/backup_notify.json

[12:34:13 - 12:35:45] Backup runs (92 seconds)
  - Processes temp copy, creates new snapshot
  - Runs validation, passes ✓
  - Cleans up temp copy
  - Process exits 0

[12:35:45] Mod: Backup succeeded! (version 42)
[12:35:45] Mod: [Chat] ✓ World backup successful (version 42, 92 seconds)
```

### Scenario: Validation Failure
```
[12:34:00] Player: /dragonbackup start
[12:34:12] Mod: Running /save-on
[12:34:13] Mod: Spawning backup process...
   → python -m dragonbackup mod-backup ... --notify-failure-path /tmp/backup_notify.json

[12:34:13 - 12:35:02] Backup runs
  - Creates snapshot version 43
  - Validation runs, fails (5 chunks have biome mismatch)
  - Writes /tmp/backup_notify.json:
    ```json
    {
      "status": "validation_failed",
      "reason": "Chunk validation failed: 5 chunks differ from stored state",
      "temp_copy_path": "/tmp/dragonbackup_20260330_xyz789"
    }
    ```
  - Process exits 2

[12:35:02] Mod: Reads /tmp/backup_notify.json
[12:35:02] Mod: [Chat to Ops] ⚠ Backup validation FAILED
         └─ Reason: Chunk validation failed: 5 chunks differ
         └─ Inspect: /tmp/dragonbackup_20260330_xyz789
         └─ Contact: Developer (this is a data integrity issue)
[12:35:02] Mod: Temp copy preserved at /tmp/dragonbackup_20260330_xyz789
[12:35:03] Mod: Snapshot version 43 is NOT READY for restoration
```

---

## Future Enhancements

### Status Channel (Post Slice A)
Lightweight file-based status updates during backup:
```json
{"version": 1, "status": "running", "progress_percent": 45, "eta_seconds": 30}
```
Mod polls this file and updates in-game status bar.

### Retention Management (Slice B)
```bash
python -m dragonbackup mod-prune \
  --store-path /path/to/store \
  --keep-count 20 \
  --policy "last_24h_hourly"
```

---

## Summary of Changes from Original Plan

1. **Temp world copies**: Full snapshot created after /save-off, backup runs on copy
2. **Always validate**: `--validate` is now the default behavior, not optional
3. **Failure notification**: JSON-based notify file allows mod to display detailed errors without parsing stdout
4. **Keep copies on failure**: Failed backups keep their temp copies for troubleshooting
5. **Ops-only notification** (optional): Can suppress user-facing errors when only ops need to troubleshoot
