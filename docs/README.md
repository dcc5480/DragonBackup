# Dragon Backup documentation

For players and server operators:

- [Installing](install.md): which jar, installation, settings, troubleshooting
- [Using Dragon Backup](guide.md): backing up, scheduling, restoring, what is kept
- [Files and folders](files.md): where settings, rules, backups and logs are kept, for
  singleplayer, servers and Bukkit
- [The command-line tool](command-line.md): restoring single files, checking stores,
  importing old backups, moving stores between computers
- [Version coverage](versions.md): which jar runs which Minecraft version
- [Validation](validation.md): what "restores exactly" means and how it is checked

For developers:

- [Building](building.md) and [testing](testing.md)
- [Mod architecture](mod-architecture.md): how the mods for every loader and version share
  their code
- [How the mods run the engine](mod-interface.md): commands, exit codes, notification files
- [The engine](java-engine.md): store formats, speed
- [Chunk diffs](chunk_diff.md): how changed chunks and NBT files are diffed
- [Future work](future-work.md) and [ideas for smaller backups](size-ideas.md)
