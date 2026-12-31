# Security

## Reporting a security problem

Please do not report security problems in a public issue. Report them privately instead:

1. Open the [Security tab](https://github.com/dcc5480/DragonBackup/security) of this
   repository and choose **Report a vulnerability**.
2. Say what someone could do with the problem and how to reproduce it. Include the version of
   Dragon Backup, the Minecraft version, the loader (Fabric, NeoForge, Forge or Bukkit) and
   the operating system.

Only the maintainer and the people you add can read the report. If you cannot use that form,
open an issue that says only that you have a security problem to report, without details, and
you will be told how to send them.

Please do not attach a store, a `private/` folder or complete logs. They can hold players'
names and addresses, and sometimes login tokens. A small test world that shows the problem is
best.

We aim to respond in a timely manner, but we can't make any guarantees. Once a fix is released,
the problem is described in the changelog, with credit to you if you want it.

## Which versions get fixes

Only the latest release gets security fixes. Newer versions can read the backups that older
versions made, so updating is safe for your backups.

## What counts as a security problem

Examples:

- Restoring or reading a store made by someone else changes files outside the folder you
  restore into, or runs a program during the restore.
- A player can use a command that their
  [level](docs/guide.md#who-can-use-it) does not allow.
- Something the documentation says is kept in the
  [private section](docs/what-is-backed-up.md#the-private-section) ends up in the part meant
  for sharing, or saved logins that are left out by default are backed up.
- A damaged or specially made store crashes a running server.

These are known and not treated as security problems:

- **What a restored backup contains.** A game folder backup brings back its mods and scripts,
  and they run when you start the game. Restore someone else's backup only if you would also
  install their modpack ([Safety](docs/what-is-backed-up.md#safety)).
- **Backups are not encrypted.** Anyone who can read the backup folder can read what is in it,
  just as they can read the world itself.
- **Problems in Minecraft, a loader or another mod.** Please report those to their authors.

If a backup is damaged or does not restore correctly, that is a serious bug, but not a secret
one: please open a normal [issue](https://github.com/dcc5480/DragonBackup/issues).
