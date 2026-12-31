# Files and folders

This page shows where Dragon Backup keeps its settings, rules, backups and logs, for when you
are looking for a file, moving an install or cleaning up. Paths are relative to the **game folder**: for
singleplayer the folder that holds `saves/` and `mods/` (`.minecraft`, or an instance's
folder in a launcher such as Prism or the CurseForge app), and for a server the server
folder. A **game folder** backup, restore or store is that of the game folder itself (mods,
configs, resource packs), without its worlds, which have their own. The
[settings](settings.md) and the [rule files](what-is-backed-up.md#leaving-more-out) each have
a page of their own.

## Singleplayer

```text
<game folder>/
├── config/dragonbackup/                 Dragon Backup's own files
│   ├── dragonbackup.json                settings
│   ├── store-location.json              where this game folder's backups are now
│   ├── dragonbackup-worlds.json         each world's schedule, last backup and progress history
│   ├── dragonbackup-players.json        each player's choices (whether they see the progress bar)
│   ├── dragonbackup-problems.json       the last errors and warnings (/dragonbackup problems)
│   ├── session.lock                     locked while a world is open, and names it, so that the
│   │                                    command-line tool does not restore into it
│   ├── rules/
│   │   ├── world-backup.txt             what world backups leave out, every world
│   │   ├── world-restore.txt            what world restores keep, every world
│   │   ├── gamefolder-backup.txt       what game folder backups leave out
│   │   └── gamefolder-restore.txt      what game folder restores keep
│   └── cli/dragonbackup-cli-<id>.jar    the backup engine, unpacked from the mod jar
├── saves/<world>/
│   └── dragonbackup/                    backed up with the world, kept as it is by restores
│       ├── rules/backup.txt             extra rules for this world only (optional; see below)
│       ├── rules/restore.txt            the same, for what restores of this world keep (optional)
│       └── dragonbackup-ops.json        permission levels in this world (LAN guests)
├── saves/.dragonbackup-restore-sessions/  a world restore prepared beside the world, when the
│                                        short-lived copies are on another drive (as restore-sessions/)
├── .dragonbackup-restore-sessions/      what restores keep while they run, and what a restore of the
│                                        game folder replaced (see below)
├── dragon_backups/                      the backups (setting backupStore)
│   ├── <world>/                         one store per world, named after its folder
│   ├── _gamefolders/<game folder>/     the game folder store (mods, configs)
│   ├── .temp-copies/                    short-lived copies made during backups and restores (tempCopyBase)
│   │   ├── dragonbackup_<time>_<n>/     a backup's copy of the world, deleted when the backup ends
│   │   │   ├── <world>/, worlds/        the copy (worlds/<world>/ for each of a server's world folders)
│   │   │   └── carried.json             the files the copy left out, unchanged since the last backup
│   │   └── restore-sessions/dragonbackup_restore_<time>/    a world restore
│   │       ├── <world>/                 the restored world, until it is swapped in
│   │       ├── kept-files.json          the files the restore did not write, as the world had them already
│   │       ├── rollback/                what it replaced in the world, until the second backup after it
│   │       ├── rollback-chunks/         after a restore of only some chunks (`restore chunks`):
│   │       │                            the files those chunks were in, as they were before it
│   │       ├── KEPT-AFTER-A-FAILED-RESTORE.txt    only if a restore failed and could not put back what
│   │       │                                it had moved: this folder stays until you delete it
│   │       ├── dragonbackup-cli-<id>.jar    a server's: the engine copy that swaps the world in after
│   │       │                                the server stops
│   │       └── world-restore-helper.log     what that swap did
│   └── orphaned-data.json               what the next backup starts delete (leftovers, replaced folders)
└── logs/latest.log                      the game's log, with Dragon Backup's lines
```

The rule files in `config/dragonbackup/rules/` apply to every world. A world's own
`dragonbackup/rules/` is for rules that only that world needs. They are inside the world's
folder so that they stay with the world when you move, copy or share it. When both say
something about the same file, the world's own rule wins
([leaving more out](what-is-backed-up.md#leaving-more-out)).

## Servers (Fabric, Forge, NeoForge)

The same as singleplayer, with these differences:

- The world is `<server folder>/<level-name>/` (`world/` by default), and its store is
  `dragon_backups/<level-name>/`. Dimension folders inside it belong to it.
- Permission levels for the whole server are in `config/dragonbackup/dragonbackup-ops.json`
  (the world's own `dragonbackup-ops.json` is for singleplayer only).

## Bukkit, Spigot and Paper

```text
<server folder>/
├── plugins/DragonBackup/                in place of config/dragonbackup/, the same files
│   ├── dragonbackup.json, store-location.json, dragonbackup-worlds.json, dragonbackup-players.json,
│   │   dragonbackup-problems.json, session.lock
│   ├── dragonbackup-ops.json            permission levels
│   ├── rules/                           the four rule files
│   └── cli/dragonbackup-cli-<id>.jar
├── world/, world_nether/, world_the_end/, <plugin worlds>/
│                                        one folder per dimension, backed up together
├── .dragonbackup-restore-sessions/      as for singleplayer, both of them
└── dragon_backups/
    ├── <main world>/                    the store of all the world folders
    ├── _gamefolders/<server folder>/   the game folder store
    ├── .temp-copies/                    as for singleplayer
    └── orphaned-data.json
```

Each world folder may have its own `dragonbackup/rules/backup.txt` and
`dragonbackup/rules/restore.txt`, read when they exist; the plugin creates them only in the
main world.

## Inside a store

Every store (`dragon_backups/<world>`, `dragon_backups/_gamefolders/<game folder>`) has the
same layout:

```text
<store>/
├── store.db                             chunks and files, every version (SQLite)
├── store.db-wal, store.db-shm           part of it while something uses the store, or after that was
│                                        stopped midway: never delete them; the next use tidies them up
├── write.lock                           held by the backup or command writing the store
├── snapshots/
│   ├── <time>_<number>.json             each snapshot's summary: name, note, time, statistics
│   └── payloads/<...>.payload.json.gz   each snapshot's list of chunks and files
└── private/                             what stays on this computer (copy a store without it to share it)
    ├── snapshots/<time>_<number>.json   full paths it came from, who asked, symbolic links
    ├── store/                           files the rules back up privately ("?" rules: logs,
    │                                    player files), a store of its own in this layout
    ├── copy-index.json                  what the last backup read (or the last restore left), so the
    │                                    next backup and restore can skip unchanged files
    ├── store-check.json                 how far the check of the stored backups is
    ├── unfinished-edit.json             only while an edit (remove, delete, rewrite, a move)
    │                                    runs: one cut short is finished by the next backup or edit
    └── logs/
        ├── dragonbackup-<year>-<month>.log    every command run for this store (a world
        │                                      backup logs its game folder store's run here too)
        ├── lag.log                      a world store's: how the game kept up during each backup
        │                                ([lag](troubleshooting.md#lag))
        └── notify/                      what the engine tells the mod while it runs
            ├── dragonbackup_notify_<time>.json      a backup's or restore's result
            └── dragonbackup_progress_<time>.json    its progress
```

For developers, [the store layout](store-layout.md) shows each table, key and file, made
from stores the engine writes.

## When backupStore is a path outside the game folder

Each game folder gets a folder of its own in that path, named after the game folder (or the
launcher instance), holding what `dragon_backups/` would:

```text
<backupStore>/<pack name>/
├── <world>/, _gamefolders/, .temp-copies/, orphaned-data.json
└── dragonbackup-game-folder.txt         which game folder this one belongs to
```

A game folder with the same name gets `<pack name> (2)`. If `tempCopyBase` is set, the
short-lived copies go there instead of `.temp-copies/`.

## Mirrors

Each folder in `mirrorFolders` ([mirrors](storage.md#mirrors)) keeps a complete copy of every
store, private sections and logs included: a mirror is there to keep the backups safe, not to
share them (share a copy of a store without its `private/` folder instead). The one exception
is `private/logs/notify/`: the mirror gets only the files about backups and restores that
failed, since the others are deleted soon anyway. A folder inside the game folder
holds the mirrors directly; one elsewhere gets a folder per game folder, as `backupStore`
does:

```text
<mirror folder>/<pack name>/
├── <world>/                             the world store's mirror, in the layout above
├── _gamefolders/<game folder>/         the game folder store's
└── dragonbackup-game-folder.txt         which game folder this one belongs to
```

## What restores keep, during and after

Restores write only inside the game folder, unless your [settings](settings.md) say otherwise:
backups or temporary copies kept elsewhere, or restores allowed to go through links. While a
restore runs, and for a while after a restore of the game folder, these files are in
`.dragonbackup-restore-sessions/` in the game folder:

| Path | What it is |
|---|---|
| `dragonbackup_restore_state_<game folder>.json` | a restore prepared, swapped or failed: read when the game or server starts again |
| `dragonbackup_restore_state_<game folder>.json.lock` | held while the restore is swapped in as the game or server closes; a server started meanwhile waits |
| `dragonbackup_restore_state_<game folder>.json.game` | held by the running game or server from the moment such a restore is ready, so that the swap can tell when it has closed |
| `dragonbackup_env_restore_<time>/` | a restore of the game folder being prepared (with the lists of the files it leaves in place, the engine copy that swaps it in, and its log) |
| `dragonbackup_restore_state_<game folder>.json.helper/` | where a restore of the game folder that must wait for the game to exit (on Windows) is settled from: the engine copy and `restore-helper.log` |
| `<game folder>__dragonbackup_old_<time>/` | what a restore of the game folder replaced; deleted at the second backup after it |
| `dragonbackup_restore_<time>/` | a server's world restore, when the backups are on another drive (as in `restore-sessions/`) |

Backups leave this folder out, and restores leave it where it is. Until what a restore replaced
is deleted, the game folder takes that much more space, and a launcher that copies or exports the
whole game folder copies it too. `/dragonbackup prune orphaned all` deletes it sooner.

Test builds before 2026-12-28 kept these files next to the game folder, in the folder that holds
it. What a restore by such a build left there is still deleted at the second backup after it.

A world restore keeps what it replaced in `dragon_backups/.temp-copies/restore-sessions/`
until the second backup after it. Chat names each of these when it matters.

## The command-line tool

The command-line tool keeps nothing of its own: the store is the folder given with
`--store`, with the layout above, and rule files are given with `--policy-file` (see
[the command-line tool](command-line.md)). An import keeps its downloads and extracted copies
in `.<store name>-import` next to the store until each snapshot is valid.
