# McBackup Fabric Mod

A server-side Fabric mod for automated Minecraft world backups with chunk-level deduplication.

## Features (Slice A)

- `/mcbackup start` - Manually trigger a backup
- `/mcbackup status` - Check backup status
- Automatic save-off/save-on lifecycle management
- Configurable backup store and temporary copy locations
- Real-time backup validation
- Player/Op notifications on success or failure

## Building

### Prerequisites

- Java 17+
- Gradle 7.0+
- Minecraft 1.20.1 (configurable in gradle.properties)

### Build Steps

```bash
cd fabric-mod
./gradlew build
```

The compiled JAR will be at `build/libs/mcbackup-<version>.jar`.

## Installation

1. Copy the JAR to your server's `mods/` directory
2. Create `config/mcbackup.json` with your configuration (see below)
3. Ensure the Python backup tool is installed on the server (via `requirements.txt`)
4. Restart the server

## Configuration

Create `config/mcbackup.json` in your server root:

```json
{
  "backupEnabled": true,
  "worldPath": null,
  "backupStore": "./backups",
  "tempCopyBase": "/tmp",
  "validate": true,
  "diffChain": "jump",
  "diffThreshold": 0.5,
  "verbose": false,
  "notifyOpsOnly": true,
  "schedulerEnabled": false,
  "schedulerIntervalMinutes": 120
}
```

### Configuration Options

| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `backupEnabled` | bool | true | Enable/disable the mod |
| `worldPath` | string | null | World path (null = use server world) |
| `backupStore` | string | "./backups" | Backup store directory |
| `tempCopyBase` | string | "/tmp" | Base directory for temp world copies |
| `validate` | bool | true | Always validate after backup |
| `diffChain` | string | "jump" | Diff chain mode: "jump" or "linear" |
| `diffThreshold` | float | 0.5 | Diff efficiency threshold |
| `verbose` | bool | false | Enable verbose logging |
| `notifyOpsOnly` | bool | true | Notify only ops (not all players) |
| `schedulerEnabled` | bool | false | Enable scheduler (Slice B, future) |
| `schedulerIntervalMinutes` | int | 120 | Scheduler interval (Slice B) |

## Permissions

The `/mcbackup` command requires operator status (permission level 4). This is enforced in the mod.

## Lifecycle

1. `/mcbackup start` is executed
2. Mod runs `/save-off` to pause chunk writes
3. Mod creates a full copy of the world to `tempCopyBase/mcbackup_<timestamp>_<random>/`
4. Mod runs `/save-on` to resume chunk writes (world is live again)
5. Mod spawns the Python backup process on the temporary copy
6. Python process:
   - Creates backup snapshot
   - Runs validation
   - Returns exit code 0 (success), 1 (backup fail), or 2 (validation fail)
7. If exit code 0: Mod deletes temp copy and posts success message
8. If exit code 2: Mod keeps temp copy and posts validation failure with troubleshooting path
9. If exit code 1: Mod keeps temp copy and posts error message

## Logs

- Mod logs: `latest.log` (standard Minecraft server log)
- Backup logs: `mc_backups/logs/` (from Python backup tool)

## Slice A vs Slice B

### Slice A (Current)
- Manual `/mcbackup start` command
- Save-off/save-on lifecycle
- Process spawning and monitoring
- Success/failure notifications

### Slice B (Future)
- Scheduled backups (cron-like intervals)
- Automatic snapshot retention (keep last N backups)
- Old snapshot pruning
- Status dashboard (web UI or in-game)

## Troubleshooting

### "Could not find mcbackup executable"
Ensure the Python backup tool is installed and `python` is in PATH.

### "Backup validation failed"
Check the temp copy directory (path shown in message). Compare against live world data to understand the discrepancy.

### "Temp world copy failed"
Ensure you have:
- Sufficient disk space
- Write permissions to `tempCopyBase`
- Unix: `cp` command available
- Windows: `xcopy` command available

## License

MIT License. See LICENSE file.
