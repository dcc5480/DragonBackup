# Changelog

What changed in each version of Dragon Backup, for the people who use it. Versions are
numbered as described in [Building from source](docs/building.md#versions).

## 0.9.0 (not released yet)

The first public release. It is a beta: it has every feature planned for 1.0.0 and has been
tested on many Minecraft versions, but few people have used it yet. Until you have seen it
work for you, keep another copy of worlds you care about.

**Backups**

- Dragon Backup backs up your world after every hour of play, while you keep playing. You
  can change the schedule for each world, or start a backup yourself with
  `/dragonbackup start`.
- It stores only the chunks and files that changed, mostly as small differences, so a long
  history takes little space. No backup is deleted automatically.
- The game folder (mods, configs and other settings) is backed up along with the world.
- Files that name players, hold their addresses or describe your computer are kept in a
  private section, apart from the rest, so that you can share a world's backups without them.

**Restores**

- You can restore the whole world, a rectangle of chunks, single files or the game folder.
  The data of every chunk and every other file in the backup comes back exactly. The only
  difference is where chunks are placed inside region files, which does not matter to Minecraft
  ([details](docs/validation.md#what-byte-exact-means)).
- A restore writes only what differs, so going back a few hours takes seconds even in a
  large world.
- Before each restore in the game, Dragon Backup backs up what the restore will replace, so
  you can undo it.

**Keeping backups safe**

- Every backup is compared with the world before it counts as done.
- Stored backups are checked again over time. Damage is reported, and repaired where
  possible from the world or from a mirror.
- A mirror is a second copy of all your backups on another drive, on a network drive or in a
  synced folder. It is updated after each backup.

**Other tools**

- The command-line tool inside every jar lists, checks, restores and edits backups without
  the game. It can also import backups made with other tools.

**Supported versions**

- Fabric 1.14.1 to 26.4.1, NeoForge 1.20.3 to 26.4.1, most Forge releases from 1.5.2 to
  26.4.1, and Bukkit servers (Spigot, Paper) from 1.8.8. The [version list](docs/versions.md)
  says which jar to use.

**Known limits**

- You cannot restore from the world list yet. If a world no longer opens, use the
  [command-line tool](docs/troubleshooting.md#a-world-no-longer-opens).
- Folia is not supported yet.
- Hardcore worlds are not backed up unless you
  [turn that on](docs/guide.md#who-can-use-it).
