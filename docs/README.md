# Dragon Backup documentation

For players and server operators:

- [Installing](install.md): which jar you need, and where to put it
- [Using Dragon Backup: a guide](guide.md): commands, who can use them, backing up, scheduling,
  restoring
- [Settings](settings.md): every setting and its default
- [What is backed up](what-is-backed-up.md): what is left out, rules, the private section,
  links, personal data, sharing backups, safety
- [Where backups are kept](storage.md): space, other drives, network drives and synced
  folders, mirrors, a nearly full disk, deleting backups
- [Troubleshooting](troubleshooting.md): common problems, lag, logs
- [Files and folders](files.md): every file Dragon Backup keeps, for singleplayer, servers
  and Bukkit
- [The command-line tool](command-line.md): restoring single files, checking stores,
  importing old backups, moving stores between computers
- [Version coverage](versions.md): which jar runs which Minecraft version
- [Validation](validation.md): what "restores exactly" means and how it is checked
- [Test results](results.md): what the latest long run showed: exact restores, store sizes
  of long-played worlds, Minecraft updates, cut-off commands, full disks

For developers:

- [Building](building.md) and [testing](testing.md); every command, option, setting and
  class the code offers is named in some doc, which `tools/docs_coverage.py` checks
- [Mod architecture](mod-architecture.md): how the mods for every loader and version share
  their code
- [How the mods run the engine](mod-interface.md): commands, exit codes, notification files
- [Chat messages](chat-messages.md): every message players can see in game, what causes it,
  and which answers come in pages
- [The engine](java-engine.md): store formats, speed
- [The store layout](store-layout.md): the database's tables, the format history, the
  snapshot files' keys and the store folders, made from stores the engine writes
- [Code flows](code-flows.md): backups, restores, mirrors, edits and the threads they run
  on, as diagrams
- [Chunk diffs](chunk_diff.md): how changed chunks and NBT files are diffed
- [Future work](future-work.md) and [ideas for smaller backups](size-ideas.md)
