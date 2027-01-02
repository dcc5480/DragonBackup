# The command-line tool

Every Dragon Backup jar (each mod jar and the Bukkit plugin) is also a command-line tool for
working with backups without starting Minecraft. **Close the world, or stop the server, before
you restore into its folder or back it up with this tool**; the other commands can be used at any
time ([while Minecraft is running](#while-minecraft-is-running)).

The tool can list and check backups, restore a whole world or single files into a folder, edit
what a store holds, back up world folders from a script, and import backups made by other tools.
This page is for server operators and anyone scripting backups. The tool needs Java 8 or newer,
which any Minecraft install has.

```bash
java -jar dragonbackup-<version>-mc.1.21.11-fabric.jar help
java -jar dragonbackup-<version>-mc.1.21.11-fabric.jar help restore-files
```

`help` lists the commands, and `help COMMAND` (or `COMMAND --help`) shows every option of a
command, with examples. This page covers what they do and when to use them; it does not
repeat every option. The examples below write `dragonbackup` for
`java -jar <your Dragon Backup jar>`. Words such as store, snapshot and game folder are
explained in the [guide](guide.md#terminology).

## Options for every command

| Option | What it does |
|---|---|
| `--store FOLDER` | The folder holding the backups to use, called a store (default: `./dragon_backups`) |
| `-q`, `--quiet` | Leave out progress lines and informational messages. Results, warnings and errors are still printed. |
| `--threads N` | Worker threads (default: the number of CPU cores, at most 8) |
| `--priority P` | `normal`, `below-normal` or `lowest`: the priority of the engine's threads. Only Windows uses it; Linux and macOS ignore it, so there, start the tool with `nice` instead (`nice -n 19 dragonbackup ...`). |

In a terminal, commands that take a while show a progress line: how far along they are (as
a percentage) and, after a few seconds, the time left. Commands that edit a store show one line per stage, such as
`Searching`, `Deleting` and `Compacting`. The line is not written when the output goes to a
file or another program. An option the command does not know is refused (exit status 2), so a
mistyped option never goes unnoticed.

## While Minecraft is running

| Command | With the world open in Minecraft |
|---|---|
| `restore`, `restore-files`, `restore-chunks` | Restoring into the folder of the open world is refused, because the game would overwrite what the restore changes and could damage the world. Restoring into any other folder works. |
| `backup` | Works, and says that the world is open. The backup is good only if the game does not save meanwhile: run `save-off` and `save-all flush` first, and `save-on` afterwards. The in-game backups do this for you. |
| Everything else | Works. These commands use only the store. |

The tool recognizes an open world by the lock that Minecraft 1.16 and later keep on it. For
earlier versions it relies on a lock that Dragon Backup holds, so with an earlier version that runs
without Dragon Backup, and with a game on another computer or in a container, it cannot tell.
Both locks end with the game, even if it crashes, so there is never a leftover one to clean up.

If you start Minecraft while a command is running:

- **During a restore into an existing world,** Minecraft 1.16 and later refuse to open that world
  until the restore is done. With earlier versions, wait for the command to finish.
- **During a backup,** the world opens as usual, and the command warns that the backup may mix
  files from before and after a save. Back the world up again.

## Running several commands at once

Commands that would get in each other's way do not run together, whether you start them or the
game does:

- **Two backups into the same store** take turns. The second one waits for the first.
- **Commands that edit a store** (`note`, `remove`, `rewrite`, `delete` and the others under
  [editing a store](#editing-a-store)) are refused while a backup or another edit is writing to it.
  A backup that starts during an edit waits for it.
- **Two restores into the same folder:** the second is refused. Restores into different folders
  can run at the same time, even from the same store.
- **A restore during a backup** is not affected by it.
- **A restore while an edit deletes or changes what it needs** can fail. It then says so and sets
  aside what it wrote, so an incomplete restore is never taken for a complete one.

## Stores

A store is the folder holding one world's backups: `store.db` (the stored data) and
`snapshots/` (what each backup contains). The mod keeps:

- `dragon_backups/<world>`: each world's store, in the game folder or server folder;
- `dragon_backups/_gamefolders/<game folder>`: the game folder backups (mods, configs).

[Files and folders](files.md) shows the rest of the layout.

Commands that only look at a store or restore from it (`list`, `info`, `stats`, `verify`,
`validate`, `find`, `restore`, `restore-files` and `restore-chunks`) never change it. A store from an older version is read
as it is, not upgraded, and a store on read-only media can be read. The one exception: the
restores, `verify` and `validate` write their lines into the store's log, if it has a log folder.

The store's log (`private/logs/dragonbackup-<year>-<month>.log`) records each command that made,
changed, checked or restored backups, exactly as it was given, including those the mod runs. If a
command failed or the computer stopped, look there for what was running. Two things are
left out: the texts given to `rewrite`, which may be what you want erased, and what follows the
`?` in a download link, which often holds a key that lets anyone with the link download the file.
`list`, `info`, `stats` and `find` are not recorded.

A command that reads a store refuses a folder that is not one, and names the stores inside it:

```text
$ dragonbackup --store dragon_backups list
Error: no backup store in /srv/mc/dragon_backups (a store is a folder holding store.db); these folders in it are stores, choose one with --store:
  /srv/mc/dragon_backups/_gamefolders/mc
  /srv/mc/dragon_backups/world
```

## Looking at backups

```bash
dragonbackup --store dragon_backups/world list                       # every snapshot
dragonbackup --store dragon_backups/world info latest                # one snapshot's details (JSON)
dragonbackup --store dragon_backups/world stats                      # what the store holds, and sizes
dragonbackup --store dragon_backups/world note 42 before the raid    # set a snapshot's note
```

Snapshots are named by number, and `latest` names the newest. `list` shows each snapshot's
number, when it was made, the Minecraft version, the number of chunks and files, how much the
snapshot added to the store (with its private section), and its name. For an imported snapshot, the time is when its
world was saved. `list --snapshots 100-120,latest` shows only those. `list --json` adds each
snapshot's note, who made it (for backups made in game), the
size of what it backed up and, for a chunk range backup, its chunks.

`info` prints everything recorded about one snapshot: when and from where it was made, the
Minecraft and mod versions, statistics, the rules used and the linked game folder snapshot.
`note` sets a snapshot's note, replacing any it had; without text it removes the note.
It is refused while a backup or an edit is writing to the store.
`stats` shows the number of snapshots and stored versions, the size of the database and its
logs, and about how much the stored versions would take without diffs.

## Checking backups

```bash
dragonbackup --store dragon_backups/world verify all                  # everything each snapshot needs is there
dragonbackup --store dragon_backups/world verify all --deep           # and rebuilds to its recorded hash
dragonbackup --store backups/survival validate latest /srv/survival/world   # the snapshot is this world, exactly
```

Every backup the mod makes is already checked against the world when it is made. `verify
--deep` checks the store on its own, for example after copying it to another drive or after
a disk error. `validate` compares a snapshot with a world folder, as the mod does after each
backup; `--full-validate` also rebuilds what the snapshot took over from earlier ones. If
anything differs, `validate` says `INVALID`. That includes files that are in the snapshot but no
longer in the world, so a world that was played since the backup is always reported as different.
[Validation](validation.md) explains what each check covers. Both commands exit with status 1 and
list what is wrong when a check fails.

### A damaged store

```bash
dragonbackup --store dragon_backups/world recover
```

A store's database (`store.db`) can be damaged by a failing disk, a copy or download cut
short, or a crash on a disk that does not finish its writes. Commands then fail with SQLite's
"database disk image is malformed". `recover` checks the database (and the private section's)
with SQLite's integrity check, and rebuilds a damaged one from every row that can still be
read.

The damaged file is never changed. It stays beside the store as `store.db.damaged-<time>`
(with its `-wal` and `-shm` files, if any) until you delete it, since other tools may recover
more from it. The `sqlite3` shell's `.recover`, for example, also reads pages the tables no
longer lead to. Then `recover` checks every snapshot as `verify all --deep` does, and lists
the incomplete ones with what each lacks:

```text
The store's database is damaged (SQLite: Tree 6 page 29: btreeInitPage() returns error code 11, and more).
Copying what can still be read into a new database...
  chunks: 597 rows copied, 1 stretch of rows unreachable
  Some rows were lost. The damaged database is kept, unchanged, as store.db.damaged-20261027-055334 (other recovery tools may get more out of it; delete it when you no longer need it).
Checking every snapshot (verify all --deep)...
Snapshot 0: 297 of 300 chunks and 1 of 1 files present, 0 damaged: INCOMPLETE
1 of 2 snapshots are complete; incomplete: [0]. ...
```

The complete snapshots restore as before. An incomplete one fails its restore where it
reaches what is lost (what the restore wrote is set aside as `<folder>.incomplete`). Even so,
`restore-files` still restores chosen files and folders from it, and an earlier snapshot may
hold the lost chunks.

Damage SQLite cannot see, such as a changed byte inside the stored data, is found by the
hashes recorded at backup time, but cannot be repaired from the store. A copy of the store on
another drive is the remedy ([mirrors](storage.md#mirrors)). `recover --force` rebuilds a
database that reads cleanly too.

### A snapshot whose manifest is missing

A snapshot's manifest (`snapshots/<time>_<n>.json`) can go missing without Dragon Backup
deleting it: deleted by hand, lost on a failing disk, or left behind when the store was
copied. Its data is still in `store.db`, and the store records which snapshots it holds, so
it knows the snapshot was not deleted:

- **Every command warns**, naming the missing snapshots.
- **The editing commands refuse to run** (`remove`, the moves, `rewrite`, `delete`), as each
  erases what no snapshot names, and only the missing one may name some of it. Nothing is
  changed.
- **Backups go on** and say so each time (in chat too). They leave the missing snapshot's data
  alone, and never take its number.
- **Mirrors keep their copy** of its files: a [mirror](storage.md#mirrors) removes no snapshot
  file while one is missing, and its sync says so.

To get it back, copy the files from a mirror (or from where the store was copied) into
`snapshots/` (and `snapshots/payloads/`; a private section's into `private/store/snapshots/`).
Without a copy, `recover --missing-snapshots` rebuilds it:

```bash
dragonbackup --store dragon_backups/world recover --missing-snapshots
```

- **Its payload still there** (`snapshots/payloads/<time>_<n>.payload.json.gz`, which lists
  everything it held): the manifest is written again around it. The snapshot restores
  exactly; only its name, note and statistics are lost ("Rebuilt: manifest lost").
- **Its payload gone too**: it is rebuilt from what was stored under its number, the rest as
  in the snapshot before it. That is a partial snapshot ("Partial: manifest lost"), restored
  only with `--allow-partial`: what changed in it is as it was, but files it no longer held
  are listed as the snapshot before held them.

Or give it up: `delete` with its number erases what only it held, as for any deleted
snapshot (`delete all` gives up every missing one too).

## Finding a player's data or a secret

Use `find` to learn whether your backups hold something before you share them, or before you
remove it from them. For example:

- **A player's data:** a player asks you to delete everything you keep about them. Search the
  world's store for their UUID and for their name.
- **A secret:** a mod's config had a password or a chat bot's token in it, and you want to give
  someone a copy of your backups. Search the game folder's store for it.
- **Personal details:** configs and logs can hold your computer's folder names, which often
  include your own name. A regular expression finds them all.

```bash
# A player, by UUID
dragonbackup --store dragon_backups/world find 0f3b9c2e-1111-2222-3333-444455556666
# Settings with "password" in them, in upper or lower case
dragonbackup --store dragon_backups/_gamefolders/server find --ignore-case password
# Paths that name a user of the computer
dragonbackup --store dragon_backups/_gamefolders/server find --regex '/(home|Users)/[^/]+/'
```

To take out what it finds, use [`remove`](#removing-files-from-backups) for whole files, or
[`rewrite`](#replacing-a-players-uuid-a-name-or-a-path) to replace only the text.

`find` searches every chunk and file version the store holds, rebuilt as it was, including
versions no snapshot uses any more. It lists each version that holds the text: the chunk or
file, where in it (NBT paths, the file's name, or its bytes), and which snapshots use it.

- A UUID is also found in the forms Minecraft and mods store it in NBT (an int array, a pair
  of longs) and in file names such as `playerdata/<uuid>.dat`.
- `--regex` takes a regular expression (Java syntax) instead, and `--ignore-case` works for
  both.
- It looks inside gzip files (old logs) and zip files of any size (a zipped world, its region
  files chunk by chunk), but not inside jars.
- `--json` prints the matches for scripts.

It reads every version, so it takes about as long as `verify --deep`.

## Patterns

`--path` (for `remove`, `move-private`, `move-main` and `restore-files`) and the rule options
(`--exclude`, `--include`, `--private` and the game folder ones) take patterns written as in
a rule file, which uses the syntax of `.gitignore`. They are matched against paths in the
world or game folder, with `/` between folders on every system. A folder always takes
everything inside it:

| Pattern | Takes |
|---|---|
| `logs/` | every folder named `logs`, anywhere, with all it holds |
| `/logs/` | only the `logs` folder at the top |
| `logs` | every file or folder named `logs`, anywhere |
| `config/a.toml` | only that file: a `/` before the end ties a pattern to the top |
| `*.log` | files by name, anywhere (`**/` for any depth inside a path) |
| `!logs/keep.txt` | keeps a path an earlier pattern took |

Patterns apply in the order given, and the last matching one decides. `--path logs/ --path
'!logs/keep.txt'` keeps that file; the other way round, the `!` comes first and takes nothing
back. A leading `?` or `>` marks a rule in a rule file and is refused here: the command
already says what happens to the paths, and what was backed up through a link is stored under
the link's path. Write `\?` or `\>` for a name that starts with one.

The finer points, for anyone writing patterns by script or porting them:

- **Case matters**, on every system: `Logs/` does not take `logs/`, even on Windows and
  macOS, whose folders ignore case.
- **`*` stays within one folder**, `**` crosses any number: `config/*.toml` takes
  `config/a.toml` but not `config/sub/b.toml`; `config/**/*.toml` takes both, as do
  `**/logs` (a `logs` anywhere) and `a/**/b` (`a/b` and `a/x/y/b`). `*` alone takes
  everything. `a/**` takes the folder `a` too, not only what is in it as in Git. Stars that
  share a name with other characters, or three and more, are plain `*`.
- **One character**: `?` (not `/`), `[abc]`, `[a-z]`, `[!x]` or `[^x]` (anything but `x`).
  In `[...]`, a `]` that comes first (`[]a]`) or after a `\` is one of the choices. A `[`
  with no `]` after it is a plain `[`. POSIX classes such as `[[:alpha:]]` are not supported,
  and a `/` cannot be inside `[...]`: it ends a folder name there, so `[!/]log` takes nothing.
  `?` cannot come first on the command line (rule files use it as a mark): write a bracket
  such as `[!x]log` instead.
- **`\` makes the next character plain**: `x\[1].txt` for `x[1].txt` (without it, `[1]` is
  a choice of one character; the `]` needs no `\`, as it is special only after a `[`), `\*`, `\#`, `\!`, and `\ ` for a space at the end. A pattern
  ending in a lone `\` is not valid: refused on the command line, and in a rule file ignored
  with a warning in every backup until it is fixed.
- **Spaces** at the start and end are dropped, unless the last is written `\ `.
- **`#`** starts a comment in a rule file; on the command line a leading `#` is refused
  (write `\#`).
- **`!` reaches into folders**: unlike Git, `!` can take back a file inside a folder an
  earlier pattern took (`logs/` then `!logs/keep.txt`).
- **Rule files add marks** at the start of a line: `?` (back up privately), `!?` (in the
  store itself), `>` (back up through a link); `\?` and `\>` for names starting with those.

## Editing a store

These commands change what a store holds. You do not need them for everyday backups and
restores; they are for removing private data, for freeing space and for sharing backups.

> **An edit cannot be undone.** `remove`, `rewrite` and `delete` erase data for good, and they do
> the same in the store's [mirrors](storage.md#mirrors), so a mirror does not bring it back.
> Before you use one:
>
> 1. Run it with `--dry-run`, which lists every path or snapshot it would take, and changes nothing.
> 2. Copy the store's whole folder somewhere else if you might want the data back.

The snapshots that remain can still be restored after an edit, but without what you took out. For
example, a world restored after `remove --path level.dat` has no `level.dat`, and Minecraft may not
open it; a `rewrite` of a short, common text can change files you did not mean. So be specific, and
check afterwards that a restore into an empty folder looks right.

An edit refuses to start while a backup of the store runs, and a backup that starts meanwhile
waits until the edit is done. After `remove` and the moves, each changed snapshot records what was
done, how many paths, and `--note`, but not the paths' names, which may be what was private.
After `rewrite` it records which files and chunks changed (below). The store's own logs
(`private/logs/`) still name the paths.

What an edit deletes is overwritten in the database and its log, not just marked free.
`remove`, `move-private`, `move-main`, `apply-private-rules`, `rewrite` and `delete` then
compact the store, giving the freed space back to the disk. The store is written anew beside
the old one, which the progress line follows (on an SSD, about a gigabyte a second). That
needs free space on its disk about the size of what the store holds; with less, the command
skips compacting with a warning, and later backups reuse the space. `--no-compact` skips it.

If an edit is interrupted (the computer stops, or the command is killed), the store stays
consistent, and every snapshot it lists can still be restored. You do not have to do anything: the
next backup or edit of the store first finishes the interrupted one, exactly as you asked for it,
and says so (in chat too, for a backup in game). You can also run the same command again to finish
it at once. Commands that only read the store, such as `list`, `verify` and `restore`, tell you that
an edit was interrupted, but do not finish it.

While a snapshot the store holds is missing its manifest, the editing commands refuse to run
([a snapshot whose manifest is missing](#a-snapshot-whose-manifest-is-missing)).

When an edit is done, the tool also updates the store's [mirrors](storage.md#mirrors), so that what
you erased does not stay in them:

- It finds the mirrors in the game's settings (`mirrorFolders`), if the store is in that game's
  backup folder. A mirror that does not exist yet is left for the next backup to make.
- `--mirror DIR` adds a mirror that the settings do not list, as for `backup --mirror`.
- `--no-mirror` updates none of them. They catch up when the next backup runs.
- If a mirror cannot be updated, for example because its drive is not connected, you get a warning.
  The edit itself is still done, and the next backup updates the mirror.

Do not edit a mirror itself: the command warns you, and the next update from its store undoes the
edit. To turn a mirror into a separate store, back up into it once.

### Removing files from backups

```bash
dragonbackup --store dragon_backups/world remove --path 'playerdata/0f3b9c2e-*.dat' --dry-run
dragonbackup --store dragon_backups/world remove --path 'playerdata/0f3b9c2e-*.dat' --note "player asked"
dragonbackup --store dragon_backups/world remove --path DIM-1/ --snapshots 0-20
```

`remove` takes the files and folders its [patterns](#patterns) select (`DIM-1/` for a
dimension's region files, say) out of the chosen snapshots. That is all of them unless
`--snapshots` says otherwise (`latest`, `5`, `0-20`, `3,7`). It then deletes every stored
version of those paths that no snapshot names any more.

If you choose only some snapshots, the others keep their files. A stored version that one of them
still uses is therefore not deleted. To erase a file completely, leave out `--snapshots`. Run `find`
afterwards to check that nothing is left.

Everything that remains can still be restored exactly, and the store stays small, even where a
remaining version was stored as a difference from a deleted one
([how](java-engine.md#removing-files-and-deleting-snapshots)).

### Moving files into or out of the private section

```bash
dragonbackup --store dragon_backups/_gamefolders/server move-private --path config/chatbridge.toml --dry-run
dragonbackup --store dragon_backups/world move-private --path 'data/somemod_players/'
dragonbackup --store dragon_backups/world move-main --path stats/
```

`move-private` moves the files and folders its patterns select from the store itself into its
private section (`private/store`, see [the private section](what-is-backed-up.md#the-private-section)),
in every snapshot that holds them. `move-main` moves them back. Use it for a file that should
have been private but was backed up before a `?` rule named it, or the other way round.
Region files move whole.

Every snapshot restores exactly as before: the stored versions move as they are, without
being computed again. They are checked where they now are before anything is taken out of the
section they were in. If interrupted, the store stays consistent (at worst a file is in both
sections, with the same content), and running the same command again finishes the job.

`move-private` is refused, before anything changes, when a path staying in the store itself
holds what is moving. That can be a copy with the same content (also a small one stored on its
own), or a log renamed with lines added, which is stored built on the old name's version.
Moving one would leave the content in what a copy of the store without `private/` shares. The
refusal (and `--dry-run`) lists every such version: move those paths too, or add
`--leave-copies` to move anyway. A moved version stored built on a path that stays is then
stored whole where it goes. Files are compared, not region files' chunks, and empty files do
not count. `move-main` is never refused for this, since a copy left in the private section keeps
nothing from anyone, but it lists such versions in a warning, as their content is now in the
store itself too.

Later backups put each path where the rules say, so change the rules too: add a `?` rule after
`move-private`, or the next backup stores the file in the store itself again (its earlier
versions stay private). A store copied without `private/` whose snapshots name a private section
is refused.

A chunk range backup lists the files and untouched region files of the snapshot it was based
on, and so shares that snapshot's private section. After a move it goes on sharing it as long as
it lists the same versions of what moved. Only when it lists other ones (a region file whose
chunks the range changed, say) does it get a private section of its own. Either way no stored
data is copied: a private section only lists versions.

### Putting everything where the rules say

```bash
dragonbackup --store dragon_backups/world apply-private-rules --last-backup-rules --dry-run
dragonbackup --store dragon_backups/world apply-private-rules --last-backup-rules --private 'data/somemod/'
dragonbackup --store dragon_backups/_gamefolders/server apply-private-rules --rules config/dragonbackup/rules/gamefolder-backup.txt
```

`apply-private-rules` moves every path a store holds to the section the rules choose, in every
snapshot: paths a `?` rule names into the private section, the others out of it, as
`move-private` and `move-main` do. Use it after a change of rules, so that earlier backups
follow them. At least one source of rules must be given. They apply in this order, the last
matching rule deciding, whatever order the options are typed in:

1. `--last-backup-rules`: the rules the latest snapshot was backed up with. Each backup
   records the rules it applied (the defaults of its version, the rule files, a world's own
   rules) in its private data, so this is exactly what that backup did. Without it, this
   version's defaults for the store's kind come first.
2. `--rules FILE` (repeatable): a rule file, such as
   `config/dragonbackup/rules/world-backup.txt`, in the order given. To repeat what the mod
   does, give the shared file first and a world's own `dragonbackup/rules/backup.txt` after it.
3. `--private PATTERN` (repeatable): a path for the private section, as a `?` rule.

Only `?` and `!?` rules matter here: nothing is removed. Moving into the private section is
refused when copies would stay behind, as for `move-private`, unless `--leave-copies`. Later
backups use the rules they are given, so make the rule files say the same.

### A private section belongs to its store

Each store records an identity (a random number) when it is made, and its private section takes
the same one. Picture a store made again beside an old `private/` folder (its `store.db` and
`snapshots/` deleted, say): it would number its snapshots over the old private ones. So every
backup, restore and edit refuses a private section with another store's identity, and names it.
Move `private/store` elsewhere or delete it.

### Deleting snapshots

```bash
dragonbackup --store dragon_backups/world delete 0-19 --dry-run
dragonbackup --store dragon_backups/world delete 3,7
```

`delete` removes whole snapshots and every stored version only they held, with placeholders
where a remaining snapshot's versions were built on them, as `remove` does. Snapshot numbers
are not used again. Deleting a game folder snapshot that a world snapshot links to is
refused, deleting nothing, unless `--force`: delete the world snapshot first. Cut short
(the computer stopping), the store stays consistent: run the same `delete` again, and it
erases what the snapshots already gone held (the next backup does it too: see
[above](#editing-a-store)). A snapshot whose manifest went missing is given up by deleting it
by number ([above](#a-snapshot-whose-manifest-is-missing)). [Deleting
backups](storage.md#deleting-backups) compares this with deleting from the game.

### Replacing a player's UUID, a name or a path

Use `rewrite` when you want to keep the world but not who is in it. For example, you want to share
a world or its backups without showing who played there, a player asked for their name to be
removed but their builds and pets should stay, or a config has a password in it that you want to
blank out in every backup.

```bash
dragonbackup --store dragon_backups/world rewrite 0f3b9c2e-1111-2222-3333-444455556666 random
dragonbackup --store dragon_backups/_gamefolders/server rewrite Alex --random --ignore-case
dragonbackup --store dragon_backups/_gamefolders/server rewrite --regex '(/home/)[^/]+/' '$1someone/'
```

`rewrite OLD NEW` replaces OLD in every chunk and file version the store holds, including
versions no snapshot uses. It replaces it in every place `find OLD` lists, so run `find` first and
read the list: a short name can also be part of other words.

- **A UUID** is replaced by another (`random` picks one, and `--json` prints it) in every
  form `find` finds it, keeping the form it was written in, and in file names:
  `playerdata/<old>.dat` becomes `playerdata/<new>.dat`. Unlike `remove`, the player's pets,
  items and other data stay in the world, no longer tied to them.
- **Anything else** is a text, or with `--regex` a regular expression whose groups NEW may
  name as `$1`. It is replaced in NBT strings and keys, file names, and other files' text,
  also inside gzip and zip files (a zipped world, its region files' chunks included).
- **`--random`** puts a random text of the same shape in place of each distinct match
  (letters by letters of the same case, digits by digits), the same one everywhere, so a name
  or a path made anonymous stays one name or path. The random texts (and a random UUID) are
  drawn from a random seed the edit keeps in its record while it runs, so a rewrite cut short
  and finished later makes the same ones. The record (in `private/`) is deleted when the
  rewrite is done.

The rewritten versions keep their numbers and are stored as diffs where one is exact, so
snapshots stay small and keep pointing at them. They are written in one transaction (one in
the store, one in its private section), so a rewrite cut short has changed none of them, or all. Each snapshot that names a rewritten version
records which files and chunks changed, so validating it against its world leaves those out.
The next backup reads those region files again, so a world that still holds OLD is backed up
as it is. `find OLD` should find nothing afterwards; the store's own logs still name OLD.

### Storing jars smaller, or restoring them faster

```bash
dragonbackup --store dragon_backups/_gamefolders/server recompress-jars
dragonbackup --store dragon_backups/_gamefolders/server recompress-jars --seconds 60
dragonbackup --store dragon_backups/_gamefolders/server recompress-jars --undo
```

A backup keeps the entries of a jar the store has no older version of as the jar has them,
compressed. That is fast to back up and to restore. `recompress-jars` stores their content
instead, which takes less room (about 15% of a first backup of a large modpack). Each entry is
decompressed and checked, and each group of entries replaces the old one in one step, so it
can be stopped at any time and goes on where it stopped next time. `--seconds N` stops it
after about N seconds. The mod runs it in the background at the lowest priority after backups
(setting `recompressJars`), and it steps aside when a backup or an edit needs the store.

Restoring recompressed jars takes longer, as each entry is compressed again: about 20 seconds
instead of 3 to 6 for a large modpack's game folder. `--undo` goes back, keeping the entries
as in the jar again. Entries stored as a diff of an older version stay diffs, which saves the
most. To keep it that way, set `recompressJars` to `false`, or the next backup recompresses
them again.

## Restoring

### A whole world

```bash
dragonbackup --store dragon_backups/world restore 42 restored-world
```

This restores snapshot 42 into the new folder `restored-world`. It does not touch your current
world. To play the restored one, swap the two folders by hand after the command has finished:

1. Stop the server, or close the world.
2. Move the current world folder somewhere else, such as `world-old`. Keep it until you are sure
   you do not need it.
3. Rename `restored-world` to the world folder's name, and move it to where that was.

Because your current world stays as it is, this command does not back it up first. If you want its
latest state in the backups too, run `/dragonbackup start` before you stop the server. The in-game
`/dragonbackup restore` replaces the world for you, and so it always makes a backup of it first.

**Should you restore the world, the game folder, or both?** Usually only the world:

- **Only the world:** something went wrong in it, such as a griefed base or a lost inventory, and
  your mods work as they should. The mods and configs you have now stay.
- **Both:** you want to go back to before you updated Minecraft or changed your mods. A world that was
  saved with newer mods can lose blocks and items when you open it with older ones, or not open at
  all, so go back with both.
- **Only the game folder:** a mod update or a changed config stopped the game from starting, and
  you have not opened the world with it since.

- **Into a new or empty folder.** A folder with files in it works too: files that are already
  as in the snapshot are not written again, which is faster, and files that the snapshot does not
  hold are left in place.
- **If the restore fails** (an incomplete snapshot, a full disk), what it wrote into a new or
  empty folder is moved to `restored-world.incomplete` (then `.incomplete-2`, ...), so it is
  not taken for the restored world. A folder that held files before is left as it is. The same
  goes for `restore-files`.
- **The game folder too.** `--restore-game-folder` also restores the game folder snapshot
  made with the world snapshot, into a folder next to the restored world named after the game
  folder, or into `--game-folder-output DIR`.
- **Game folders need `--confirm`.** A game folder holds mods and scripts, which run when the
  game starts. So restoring one (with `--restore-game-folder`, or from a game folder store)
  needs `--confirm` too. Without it the command stops with a warning before writing anything,
  as the in-game restore asks for `/dragonbackup restore confirm`.
- **Links.** A snapshot with symbolic links that point outside the restored folder is refused
  unless `--outside-links ignore` restores it without them, or `--outside-links on` makes them
  again too. Use `on` only for your own backups
  ([symbolic links](what-is-backed-up.md#symbolic-links)).
- **Partial snapshots** (an import from a zip cut off before its end or from an incremental
  backup, or a backup cut off before it finished and kept with `--keep-cut-off`) are restored
  only with `--allow-partial`,
  and never in game. What such a snapshot lacks is as the snapshot before it had it.

Restores do not fill the disk completely. They keep 1 GB free, or a tenth of the restored size,
whichever is larger. For example, to restore a 30 GB world you need 33 GB of free space: 30 GB
for the world, and 3 GB that stays free.

- If there is less when you start, the restore is refused, and nothing is written.
- If other programs use up the space while the restore runs, it stops, and what it wrote is set
  aside as for any failed restore.

`--keep-free` sets another amount to keep free (`0`: none), for `restore`, `restore-files` and
`restore-chunks`. `restore-chunks` keeps only 1 GB free, as it rewrites only a few region files.

### Single files

`restore-files` restores only the files you name, keeping their folders:

```bash
# A player's inventory and position (playerdata/<their UUID>.dat), from the world's store
dragonbackup --store dragon_backups/world restore-files 42 out --path 'playerdata/<uuid>.dat'

# Every config file, from the game folder store
dragonbackup --store dragon_backups/_gamefolders/mc restore-files latest out --path config/

# All advancement files
dragonbackup --store dragon_backups/world restore-files 42 out --path 'advancements/*.json'
```

`--path` takes a file, a folder (everything in it) or a [pattern](#patterns), relative to the
world or game folder, and can be given several times. `/level.dat` is only the world's own,
while `level.dat` would also take a copy's further down. Region files that match are rebuilt
whole. World files are in the world's store; mods, configs and other game files are in the
game folder store. Copy the files from `out` into place while the server is stopped (or the
world closed). The command exits with status 1 if nothing matched.

### Part of a world

```bash
dragonbackup --store dragon_backups/world restore-chunks 42 world --blocks --from -200,-200 --to 150,120 --dry-run
dragonbackup --store dragon_backups/world restore-chunks 42 world --blocks --from -200,-200 --to 150,120
```

This puts back the chunks between two corners into the world folder, in place, and leaves the
rest as it is now. Stop the server (or close the world) first.

- `--blocks` takes block coordinates (as on the F3 screen) instead of chunk coordinates;
  every chunk the area touches is restored whole. An area is therefore never empty: from `20,20` to
  `20,20` is the one chunk around that block, and from `20,20` to `20,200` is the row of 12
  chunks that the line crosses.
- `--dimension` picks `the_nether`, `the_end`, a modded dimension's id (`mymod:mining`) or a
  region folder (`DIM7/region`).
- The entity and point-of-interest data of those chunks (Minecraft 1.17 and later) comes back
  with the blocks; `--no-related` restores only the blocks.
- The region files it changes are copied to `world.chunk-restore-backup-<time>/` first, and
  `--dry-run` only reports what would change.
- A dimension the rules made private is restored from the store's private section.
- If the snapshot holds one of the region files as a damaged file (Minecraft or the computer
  stopped while it was being written), single chunks cannot be taken from it, and the command
  stops before it changes anything. `restore-files` restores that region file whole.
- If a step fails part way, the region files already written are put back as they were.

It refuses chunks saved by a newer Minecraft version than the world's, which the game cannot
read, and on Forge 1.7.10 chunks whose block ids mean other blocks in the world. It then exits
with status 3; `--force` restores them anyway. Chunks from an older version are restored, and
Minecraft upgrades them when it loads them.

A snapshot made by a chunk range backup (below) restores whole as the snapshot before it, with
the range's chunks from it. `restore-chunks` puts back only its chunks, and warns when asked
for chunks outside them.

## Backing up from the command line

```bash
dragonbackup --store backups/survival backup /srv/survival/world --game-folder /srv/survival
```

This backs up a world folder (and its game folder) as an in-game backup does. You need the Dragon
Backup jar to run it, but the jar does not have to be installed in the game's `mods/` folder. So
you can use it where the mod cannot run, or without starting the game: for a vanilla server, for a
world from an old computer, or in a script.

Back up a world that nothing is writing to: stop the server, or run `save-off` and `save-all flush`
first and `save-on` afterwards. `--no-game-folder` backs up only the world. One of the two options
must be given.

| Option | What it does |
|---|---|
| `--game-folder DIR` | Also back up this game folder, into the game folder store, linked to the world snapshot |
| `--game-folder-store DIR`, `--game-folder-name N` | Where the game folder store is (default: `_gamefolders/<name>` next to the world store) and its name (default: the folder's name) |
| `-n N`, `--name N` | A name for the snapshot, shown by `list` |
| `--note TEXT` | A note kept with the snapshot |
| `--keep-free SIZE` | Space to keep free on the store's disk (and on each mirror's), such as `5GB` (default: 1 GB, or a tenth of what is backed up if more; `0`: none) |
| `--mirror DIR` | Afterwards, bring a [mirror](storage.md#mirrors) of the store up to date in `DIR` (repeatable) |
| `--read-all` | Read every file, also those unchanged in size and time (see below) |
| `--diff-threshold F` | Keep a diff only if it is smaller than F times the whole chunk or file (default 0.5, as the setting `diffThreshold`) |
| `--disable-diffs` | Store changed chunks and files whole instead of as diffs |
| `--keep-cut-off` | If the backup before this one was cut off, keep what it wrote as a partial snapshot instead of deleting it |
| `--from`, `--to`, `--blocks`, `--dimension` | Back up only the chunks between two corners (below) |
| `--exclude`, `--include`, `--private`, `--policy-file` and their `--game-folder-` forms | Rules ([rule order](#rule-order)) |

Like an in-game backup, it keeps space free on the store's disk. It refuses to start with less
free, and stops before leaving less, making no snapshot
([when the disk is nearly full](storage.md#when-the-disk-is-nearly-full)). If the disk fills
anyway, the backup stops the same way and says the disk is full, with how much is free.

Files whose size and modification time are as the last backup found them are not read again,
except a 24th of their bytes at each backup (the files read longest ago), so each is read
again within about 24 backups. `--read-all` reads them all
([files not read again](java-engine.md#files-not-read-again)).

```bash
dragonbackup --store backups/survival backup /srv/survival/world --blocks --from -200,-200 --to 150,120
```

This backs up only the chunks between two corners: a chunk range backup, as
`/dragonbackup start chunks` makes. The snapshot lists the rest of the world as the snapshot
before it had it. `--dimension` works as for `restore-chunks`. A chunk range backup has no
game folder.

### Rule order

When several rules match a path, the last one decides. `backup` (and `import`) apply, in
this order:

1. the built-in defaults for a world or a game folder;
2. `--policy-file` (the mod passes its shared `world-backup.txt` or
   `gamefolder-backup.txt` here);
3. the folder's own rules, `dragonbackup/rules/backup.txt`, from top to bottom;
4. every `--exclude`, then every `--include` (a `!` rule), then every `--private` (a `?`
   rule), in the order given within each kind.

The kinds keep this order however the options are typed: `--private logs/ --exclude logs/`
still backs logs up privately, since `--private` comes last. Options come after every rule
file, so `--exclude` leaves a path out even where a rule file takes it back with `!` or backs
it up privately. The store itself is always left out, as are the four names in
[what is backed up](what-is-backed-up.md#what-is-left-out-by-default).
`--game-folder-exclude`, `--game-folder-include`, `--game-folder-private` and
`--game-folder-policy-file` work the same way for the game folder. Patterns given as options
are [patterns](#patterns) without rule-file marks: a leading `?` or `>` is refused (`--private`
is for the first; links to follow go in a rule file).

## Importing old backups

`import` turns backups you already have (folders of world copies, zip and other archives, or
links to them) into one store, oldest first. Every snapshot is checked against its source
before the next one starts, and the store takes a fraction of the space of the copies. In one
real import, 147 distinct copies of a modded server's world, found among 431 copies (2,380 GiB
in all), became a 6.9 GiB store
([details](java-engine.md#six-years-of-a-modded-server)).

```bash
dragonbackup --store imported/survival import /backups/*/world
dragonbackup --store imported/survival import /backups/*/server/world --game-folders /backups/*/server
dragonbackup --store imported/survival import --sources-file links.txt --restore-check --report import.jsonl
```

Two things to know before you import:

- **Give each world its own store.** An import goes into the store you name with `--store`,
  whatever the world is called. If you were given a world with the same name as one of yours, import
  it into a new folder such as `imported/friends-world`, not into `dragon_backups/<your world>`. In
  your own store, its snapshots would be added after yours: nothing would be overwritten, but the
  newest snapshot would be of the other world.
- **Import only backups you trust.** Importing one only reads it, and starts nothing in it. But a world
  from someone else can hold data packs, and a game folder holds mods and scripts, which run once you
  restore it and start the game. The same goes for links: the file is downloaded and read as an
  archive, so use only links to sites you trust ([safety](what-is-backed-up.md#safety)).

The rest of this section describes what an import accepts, and how it orders and checks it:

- **Sources:**
  - world folders, or folders holding one (a server folder);
  - archives (`.zip`, `.tar`, `.tar.gz` read directly; `.7z`, `.rar`, `.tar.xz` and others
    through the system's `tar` or 7-Zip);
  - `http(s)` links to either;
  - `--sources-file` lists one per line (`#` starts a comment).
  - Hard links in a tar archive are imported as the files they name. Symbolic links in it are
    left out, with a warning.
- **Finding the world:** the world is the shallowest folder holding `level.dat` (or only
  `level.dat_old`, as a copy made while the game was writing `level.dat` again has). If
  several are equally shallow (a Bukkit server's `world`, `world_nether`, ...), `--world
  PATH` picks one, and the others are imported into their own stores. `--world-name` sets
  the world name recorded in the snapshots.
- **Game folders** (the folder around a world: mods, configs, server files):
  - `--game-folders SRC...` lists game folder sources (folders, archives or links) that
    pair with the world sources by position: the first with the first world, and so on.
    It takes every value up to the next option, so it comes after the worlds. `-` (or an
    empty value) stands for no game folder at that position, and `-` among the worlds for
    a game folder without a world. Game folders and worlds left over on either side are
    imported on their own. `--game-folder-sources-file` lists them one per line, with `-`
    or an empty line for a gap.
  - `--game-folder SRC` (repeatable) adds a game folder imported on its own.
  - A game folder naming the same folder or archive as its world is that folder (or the
    archive's single top-level folder), without the world. Game folder snapshots go to
    `_gamefolders/<name>` next to the store (or `--game-folder-store`), named after the
    first game folder (or `--game-folder-name`), as `backup --game-folder` does, and
    a paired one is linked to its world snapshot.
  - Their rules are those of game folder backups, changed with `--game-folder-exclude`,
    `--game-folder-include`, `--game-folder-private`, `--game-folder-policy-file` and each
    folder's own `dragonbackup/rules/backup.txt`; the store and the import's own files are
    left out.
  - Imported snapshots do not record the source as the place to restore the game folder to,
    so an in-game restore never writes into an archive.
- **Order** (`--sort`):
  - `saved` (the default) orders by when the game last saved each world (`LastPlayed` in its
    `level.dat`), read without extracting: folders, `.zip`, `.tar` and `.tar.gz` files in
    place, and `.zip` links from servers that send byte ranges (only the zip's directory and
    `level.dat` are fetched). Other sources (other archives or links) need `--sort given`. A
    game folder without a world sorts by its newest file.
  - Region files can change without `level.dat` being saved (chunks saved as they unload
    between autosaves, a server stopped without saving). So worlds with the same
    `LastPlayed` are ordered by the newest chunk save time in their region files (not read
    from links), then by their newest file's modification time, then as given. Tied worlds
    with different contents that only the given order could place get a warning.
  - `given` keeps the order given.
  - A world saved earlier than the one before it gets a warning.
- **Snapshots:** each is named after its source's file or folder name without the archive
  suffix (`Backup-world-2021-12-3` for `.../Backup-world-2021-12-3.zip`). Sources that share
  a name also get the folders where their paths differ, with the folders they share after
  that shown as `...` (`monthly.2/.../world` for `/backups/monthly.2/srv/world`). Each is
  dated when its world was saved, not when it was imported. A source identical to the one
  before it is reported as `unchanged` and costs only a few kilobytes.
- **Checks:**
  - Every file of every source is read, also those whose size and modification time are the
    same as in the source before, and each snapshot is validated against its source before
    the next one starts. If a file is the same in two sources that follow each other, it is read
    once in the second. A new or changed file is read twice, once to store it and once to check
    what was stored (and a third time with `--restore-check`). An archive is extracted once.
  - `--trust-times` does not read, nor check, files whose size and modification time are the
    same as in the source before (files of 1 MiB or more are also sampled), as a backup
    does. It saves time for folders of copies made close together, most of all on a hard
    disk or a network drive; an archive is extracted whole anyway. A file changed without a
    new modification time, as some mods write theirs on Windows, then keeps its earlier
    content in the snapshots until it is read in its turn, within 24 sources.
  - `--restore-check` also restores it in memory and compares every file with the source,
    region files chunk by chunk, byte for byte; nothing is written to disk. Region files and
    files whose entries are the same as in the previous snapshot, which passed this check,
    are not restored again: validation has already matched them to the same hashes.
  - At the end, `verify all --deep` checks the whole store (and the game folder store).
  - The first failure stops the import with exit status 1, and a failed download is kept.
  - Sources that cannot be read, such as an empty file, are listed with the reason before
    anything is imported (with `--sort given`, when their turn comes). So are archives that
    hold no world (no `level.dat` or `level.dat_old`) or a file name this system does not
    allow. `--skip-unreadable-sources` leaves such sources out whole, imports the others, and
    lists what it left out as warnings and in the report (`"skipped"`). An import that is left
    with nothing to import fails.
    When only one source of a world and game folder pair cannot be read, the other is still
    imported on its own.
- **Cut-off zips:** a zip copied while it was still being written ends early. Everything in
  it before the cut is whole, and is imported as a partial snapshot, named `Partial: cut-off
  zip (...)`. What the zip lost is listed as it was in the snapshot before (as a
  [chunk range backup](java-engine.md#chunk-range-backups) lists the rest of the world), so
  the next snapshot is stored as small as usual; a region file the cut falls in keeps its
  whole chunks. Nothing tells a file the zip lost from one deleted since, so a partial
  snapshot is not restored unless you ask (`restore --allow-partial`; never in game), and
  `private/logs/partial-snapshot-<number>.json` in the store lists exactly what the zip held.
  `restore-files` restores its files one by one. What was read of any other file the cut
  falls in is kept as `.dragonbackup-partial/<path>`, restored only by
  `restore-files --path /.dragonbackup-partial/`. `--no-partial` treats cut-off zips as
  unreadable instead.
- **Incremental and differential backups:** some backup mods save space by zipping only the files
  that changed since the last backup (incremental) or since the last full one (differential). On
  its own, such a zip is missing most of the world. `import` joins it to the snapshot before it:
  the files it lacks are listed as they were there, so the snapshot holds the whole world. Give
  the full backup and all the zips after it together, and they are imported in order.
  - It recognizes them by a `metadata.json` that lists them, by names ending in `-partial`, or by
    what they hold: files of the last whole world are missing, and none of the region files that
    are there is unchanged. A copy of a whole world nearly always has unchanged region files, so
    a world with trimmed chunks or a deleted dimension is still imported whole.
  - Each one gives a warning that says how it was recognized. If one that you import is not
    recognized, name it after `--incremental`. If a whole world is taken for one, add
    `--no-incremental`.
  - These zips do not record which files were deleted, so a file deleted between two of them stays
    in the snapshots until the next full backup. For that reason the snapshots are partial, named
    `Partial: incremental backup`: `restore` needs `--allow-partial`, and the game does not
    restore them.
  - A warning names the zips a chain needs that were not given. Files that changed only in those
    are as they were before.
- **Warnings:** paths the rules leave out (a mod's `backup/` folder, for example), sources out
  of order or tied, and damaged region files (kept as ordinary files, see
  [validation](validation.md#what-byte-exact-means)) go to the terminal and the store's log.
  `--exclude`, `--include`, `--private`, `--policy-file` and each world's own
  `dragonbackup/rules/backup.txt` change the rules as for `backup`.
- **Files:**
  - Local sources are only read.
  - Downloads and extracted copies go to `--temp-base` (by default `.<store name>-import`
    next to the store) and are deleted once their snapshot is valid.
  - An import keeps at least 1 GB free on the disks it writes to (on the store's disk a tenth of
    the source being imported, if that is more), and stops before less is left. `--keep-free`
    sets another amount (`0`: none). After making room, run the same command again to continue.
- **Resuming:** running the same command again skips sources already imported, so an
  interrupted import continues where it stopped.
- **Report:** `--report` appends one JSON line per snapshot (sizes, timings, ignored paths,
  backup statistics, and the game folder snapshot's).

## Moving stores between computers

A store is an ordinary folder: copy it whole (while no backup is running) and point `--store`
or the mod's `backupStore` at the copy. Its `private` folder holds this computer's paths, who
made each backup and the private section of the backups
([sharing backups](what-is-backed-up.md#sharing-backups)); a copy without it still restores,
without the private files.

Stores work the same on Windows, macOS and Linux, and can move between them, with one limit.
Windows cannot hold some file names that Linux and macOS allow: names containing `<>:"|?*`,
names ending in a dot or space, and device names such as `aux.txt`. Restoring on Windows a
store made elsewhere skips such files, names each one, and reports the restore as failed;
restore those on Linux or macOS.

## Exit status

| Status | Meaning |
|---|---|
| `0` | Success |
| `1` | Failure, with the reason on the terminal (a check that found a problem, a restore that failed, nothing matched) |
| `2` | A usage error: an unknown command or option, a missing argument, a folder that is not a store |
| `3` | `restore-chunks` refused chunks (a newer Minecraft version; block ids that differ) |

Dragon Backup also runs this tool itself for in-game backups and restores, with commands of their
own such as `mod-backup`. Those use `2` and `3` differently; they are described in
[the mod interface](mod-interface.md).
