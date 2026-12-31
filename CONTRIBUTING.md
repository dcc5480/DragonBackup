# Contributing to Dragon Backup

Bug reports, ideas and code are all welcome. For security problems, follow
[SECURITY.md](SECURITY.md) instead of opening an issue.

## Reporting a bug

First see whether [Troubleshooting](docs/troubleshooting.md) covers it. If not, open an
[issue](https://github.com/dcc5480/DragonBackup/issues) with:

- the version of Dragon Backup, the Minecraft version, and the loader and its version
- the operating system, and whether it happened in singleplayer or on a server
- what you did, what you expected and what happened instead
- the messages from `/dragonbackup problems`, if there are any
- the parts of the logs around that time ([where the logs are](docs/troubleshooting.md#logs))

**Logs can hold player names, addresses, chat and the folders on your computer**, so look
through them before you post them. Never post a `private/` folder or an `hs_err_pid` file:
the latter can hold a token that signs in as you.

If a backup did not restore correctly, please keep the store and the world as they are until
the problem is understood.

## Suggesting a feature

Look through [future work](docs/future-work.md) first, since your idea may already be there.
Then open an issue that describes the problem you want solved, not only the solution.

## Changing the code

For anything larger than a small fix, please open an issue before you start, so that we can
agree on the approach.

1. [Building from source](docs/building.md) explains which project builds which jar.
   [Mod architecture](docs/mod-architecture.md) and [the engine](docs/java-engine.md)
   explain how the code works.
2. Add a test that fails without your change. Most changes to the engine can be tested through
   the command-line tool (`tests/ci`).
3. Run the tests for what you changed. [Testing](docs/testing.md#quick-start) lists the
   commands. For the engine and the code the mods share, they are:

   ```bash
   (cd core && ./gradlew test cliJar)
   python3 -m pytest
   ```

   Changes to a mod also need the game tests for that loader. If you cannot run them, say so
   in the pull request.
4. Update the documentation if people will notice the change. A test checks that every
   command, option and setting is documented.

Some rules that matter in this project:

- **Backups must stay exact.** The data of every chunk and every other backed-up file has to
  come back unchanged ([what that covers](docs/validation.md#what-byte-exact-means)). Every
  version of Dragon Backup also has to read the stores of all earlier versions, so please
  discuss a change to the store format first.
- **Nothing is deleted without being asked.** Features that delete backups are off by default.
- **The engine and the shared code run on Java 8**, because old Minecraft versions do.

## What you may contribute

- **Your own work.** Do not copy code from other projects, from Minecraft or from decompiled
  mods, even with small changes. Using an idea from another project is fine if you write the
  code yourself, without following theirs line by line. If you think a piece of someone else's
  code is needed, ask first, and name its source and license.
- **If you used an AI tool**, say so in the pull request. You are responsible for the result:
  read it, understand it and test it as you would your own code.
- **Images are made by people.** We do not accept AI-generated art.
- **No worlds, logs or other data from other people.** Test data in the repository comes only
  from worlds made for this project.

By contributing, you agree that your contribution is published under the
[MIT License](LICENSE), like the rest of the project.
