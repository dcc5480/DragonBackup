# Files and folders

This page shows where Dragon Backup keeps its settings, rules, backups and logs, for when you
are looking for a file, moving an install or cleaning up. Paths are relative to the **game folder**: for
singleplayer the folder that holds `saves/` and `mods/` (`.minecraft`, or an instance's
folder in a launcher such as Prism or the CurseForge app), and for a server the server
folder. An **environment** backup, restore or store is that of the game folder itself (mods,
configs, resource packs), without its worlds, which have their own. The
[settings](settings.md) and the [rule files](what-is-backed-up.md#leaving-more-out) each have
a page of their own.

## Singleplayer

```text
<game folder>/
├── config/dragonbackup/                 Dragon Backup's own files
│   ├── dragonbackup.json                settings
│   ├── store-location.json              where the backups are now (written when backupStore changes)
│   ├── dragonbackup-worlds.json         each world's schedule, last backup and progress history
│   ├── dragonbackup-players.json        each player's choices (whether they see the progress bar)
│   ├── rules/
│   │   ├── world-backup.txt             what world backups leave out, every world
│   │   ├── world-restore.txt            what world restores keep, every world
│   │   ├── environment-backup.txt       what environment backups leave out
│   │   └── environment-restore.txt      what environment restores keep
│   └── cli/dragonbackup-cli-<id>.jar    the backup engine, unpacked from the mod jar
├── saves/<world>/
│   └── dragonbackup/                    backed up with the world, kept as it is by restores
│       ├── rules/backup.txt             this world's own rules, after world-backup.txt (optional)
│       ├── rules/restore.txt            after world-restore.txt (optional)
│       └── dragonbackup-ops.json        permission levels in this world (LAN guests)
├── saves/.dragonbackup-restore-sessions/  a world restore prepared beside the world, when the
│                                        short-lived copies are on another drive (as restore-sessions/)
├── .dragonbackup-restore-sessions/      a restore's files, where the folder holding the game folder
│                                        cannot be written to (see below)
├── dragon_backups/                      the backups (setting backupStore)
│   ├── <world>/                         one store per world, named after its folder
│   ├── _environments/<game folder>/     the environment store (the game folder: mods, configs)
│   ├── .temp-copies/                    short-lived copies made during backups and restores (tempCopyBase)
│   │   ├── dragonbackup_<time>_<n>/     a backup's copy of the world, deleted when the backup ends
│   │   │   ├── <world>/, worlds/        the copy (worlds/<world>/ for each of a server's world folders)
│   │   │   └── carried.json             the files the copy left out, unchanged since the last backup
│   │   └── restore-sessions/dragonbackup_restore_<time>/    a world restore
│   │       ├── <world>/                 the restored world, until it is swapped in
│   │       ├── rollback/                the world it replaced, until the second backup after it
│   │       ├── rollback-chunks/         a chunk restore's: the chunks it replaced
│   │       ├── dragonbackup-cli-<id>.jar    a server's: the engine copy that swaps the world in after
│   │       │                                the server stops
│   │       └── world-restore-helper.log     what that swap did
│   └── orphaned-data.json               what the next backup starts delete (leftovers, replaced folders)
└── logs/latest.log                      the game's log, with Dragon Backup's lines
```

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
│   ├── dragonbackup.json, store-location.json, dragonbackup-worlds.json, dragonbackup-players.json
│   ├── dragonbackup-ops.json            permission levels
│   ├── rules/                           the four rule files
│   └── cli/dragonbackup-cli-<id>.jar
├── world/, world_nether/, world_the_end/, <plugin worlds>/
│                                        each its own world, with its own store
├── .dragonbackup-restore-sessions/      as for singleplayer, both of them
└── dragon_backups/
    ├── world/, world_nether/, ...       one store per world folder
    ├── _environments/<server folder>/   the environment store
    ├── .temp-copies/                    as for singleplayer
    └── orphaned-data.json
```

Each world folder may have its own `dragonbackup/rules/backup.txt` and
`dragonbackup/rules/restore.txt`, read when they exist; the plugin creates them only in the
main world.

## Inside a store

Every store (`dragon_backups/<world>`, `dragon_backups/_environments/<game folder>`) has the
same layout:

```text
<store>/
├── store.db                             chunks and files, every version (SQLite)
├── write.lock                           held by the backup or command writing the store
├── snapshots/
│   ├── <time>_<number>.json             each snapshot's summary: name, note, time, statistics
│   └── payloads/<...>.payload.json.gz   each snapshot's list of chunks and files
└── private/                             what stays on this computer (copy a store without it to share it)
    ├── snapshots/<time>_<number>.json   full paths it came from, who asked, symbolic links
    ├── store/                           files the rules back up privately ("?" rules: logs,
    │                                    player files), a store of its own in this layout
    ├── copy-index.json                  what the last backup read, so the next can skip unchanged files
    ├── unfinished-edit.json             only while an edit (remove, delete, rewrite, a move)
    │                                    runs: one cut short is finished by the next backup or edit
    └── logs/
        ├── dragonbackup-<year>-<month>.log    every command run for this store (a world
        │                                      backup logs its environment store's run here too)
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
├── <world>/, _environments/, .temp-copies/, orphaned-data.json
└── dragonbackup-game-folder.txt         which game folder this one belongs to
```

A game folder with the same name gets `<pack name> (2)`. If `tempCopyBase` is set, the
short-lived copies go there instead of `.temp-copies/`.

## Mirrors

Each folder in `mirrorFolders` ([mirrors](storage.md#mirrors)) keeps a complete copy of every
store, private sections and logs included: a mirror is there to keep the backups safe, not to
share them (share a copy of a store without its `private/` folder instead). Of the status
files under `private/logs/notify/`, only those of runs that failed go with it, as the store
keeps them for good; the others stay with the store. A folder inside the game folder
holds the mirrors directly; one elsewhere gets a folder per game folder, as `backupStore`
does:

```text
<mirror folder>/<pack name>/
├── <world>/                             the world store's mirror, in the layout above
├── _environments/<game folder>/         the environment store's
└── dragonbackup-game-folder.txt         which game folder this one belongs to
```

## Beside the game folder, during and after restores

A restore writes these next to the game folder (in its parent folder), never inside other
folders:

| Path | What it is |
|---|---|
| `dragonbackup_restore_state_<game folder>.json` | a restore prepared, swapped or failed: read when the game or server starts again |
| `dragonbackup_restore_state_<game folder>.json.lock` | held while the restore is swapped in as the game or server closes; a server started meanwhile waits |
| `dragonbackup_env_restore_<time>/` | an environment restore being prepared (with the engine copy that swaps it in, and its log) |
| `dragonbackup_restore_state_<game folder>.json.helper/` | where a game folder restore that must wait for the game to exit (on Windows) is settled from: the engine copy and `restore-helper.log` |
| `<game folder>__dragonbackup_old_<time>/` | the game folder as it was before an environment restore; deleted at the second backup after it |

Some games and servers can write only inside their own folder: a server in a container (as
many hosting panels run them), or a game a launcher runs in a sandbox. In others the
game folder is a drive of its own, mounted in another folder. A restore then keeps these
files in `.dragonbackup-restore-sessions/` in the game folder instead. Backups leave
that folder out, and restores leave it where it is.

A world restore keeps what it replaced in `dragon_backups/.temp-copies/restore-sessions/`
until the second backup after it. Chat names each of these when it matters.

## The command-line tool

The command-line tool keeps nothing of its own: the store is the folder given with
`--store`, with the layout above, and rule files are given with `--policy-file` (see
[the command-line tool](command-line.md)). An import keeps its downloads and extracted copies
in `.<store name>-import` next to the store until each snapshot is valid.
