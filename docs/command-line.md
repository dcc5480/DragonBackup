# The command-line tool

Every Dragon Backup jar (the mods and the Bukkit plugin) is also a command-line tool for
working with backups without starting Minecraft: list and check them, restore a whole
world or single files into a folder, back up world folders, and import backups made by
other tools. It needs Java 8 or newer, which any Minecraft install has.

```bash
java -jar dragonbackup-0.9.0-mc.1.21.11-fabric.jar help
java -jar dragonbackup-0.9.0-mc.1.21.11-fabric.jar help restore-files
```

`help` lists the commands, and `help COMMAND` (or `COMMAND --help`) shows a command's
options and examples. The examples below write `dragonbackup` for
`java -jar <your Dragon Backup jar>`. In a terminal, `backup`, `restore`, `restore-chunks`,
`validate`, `verify`, `import`, `find`, `remove`, `move-private`, `move-main`, `rewrite` and `delete` show a progress line
(the share done and, after a few seconds, the time left; the editing commands show one per
stage, such as `Searching`, `Deleting` and `Compacting`); `-q` turns it off, and it is not
written when the output goes to a file or another program.

## Stores

A store is the folder holding one world's backups: `store.db` (the stored data) and
`snapshots/` (what each backup contains). The mods keep:

- `dragon_backups/<world>`: each world's store, in the game folder or server folder;
- `dragon_backups/_environments/<game folder>`: the environment backups (mods, configs).

Every command takes the store with `--store`. Commands that only look at a store or
restore from it (`list`, `info`, `stats`, `verify`, `validate`, `find`, the restores) never
change it: a store from an older version is read as it is, not upgraded, and one on
read-only media can be read. Only a restore writes a line into the store's log, if the
store has a log folder. A command that reads a store refuses a folder that is not one, and
names the stores inside it:

```text
$ dragonbackup --store dragon_backups list
Error: no backup store in /srv/mc/dragon_backups (a store is a folder holding store.db); these folders in it are stores, choose one with --store:
  /srv/mc/dragon_backups/_environments/mc
  /srv/mc/dragon_backups/world
```

## Looking at backups

```bash
dragonbackup --store dragon_backups/world list           # every snapshot
dragonbackup --store dragon_backups/world info latest    # one snapshot's details (JSON)
dragonbackup --store dragon_backups/world stats          # sizes
dragonbackup --store dragon_backups/world note 42 before the raid   # set a snapshot's note
```

`list` shows each snapshot's number, when it was made (for an imported one, when its world
was saved), the Minecraft version, the number of chunks and files, how much it added to
the store and its name. Snapshots
are named by number; `latest` names the newest. `list --json` adds each snapshot's note,
who made it (from the mods), the size of what it backed up and, for a chunk range backup,
its chunks.

## Checking backups

```bash
dragonbackup --store dragon_backups/world verify all          # everything each snapshot needs is there
dragonbackup --store dragon_backups/world verify all --deep   # and rebuilds to its recorded hash
```

Every backup the mods make is already checked against the world when it is made. `verify
--deep` checks the store on its own, for example after copying it to another drive or
after a disk error. See [validation](validation.md) for what each check covers.

### A damaged store

```bash
dragonbackup --store dragon_backups/world recover
```

If a store's database (`store.db`) is damaged, by a failing disk, a copy or download cut
short, or a crash on a disk that does not finish its writes, commands fail with SQLite's
"database disk image is malformed". `recover` checks the database (and the private
part's) with SQLite's integrity check, and rebuilds a damaged one from every row that can
still be read. The damaged file is never changed: it stays beside the store as
`store.db.damaged-<time>` (with its `-wal` and `-shm` files, if any) until you delete it,
since other tools may recover more from it (for example the `sqlite3` shell's `.recover`,
which also reads pages the tables no longer lead to). Then it checks every snapshot as `verify all --deep` does, and
lists the incomplete ones with what each lacks:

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
reaches what is lost (what it wrote is set aside as `<folder>.incomplete`), but `restore-files` still restores chosen files and folders from it,
and an earlier snapshot may hold the lost chunks. Damage SQLite cannot see (a changed byte
inside the stored data) is found by the hashes recorded at backup time, but cannot be
repaired from the store; keeping a copy of the store on another drive is the remedy. A
damaged file in `snapshots/` loses that snapshot. `recover --force` rebuilds a database
that reads cleanly too.

## Finding a player's data or a secret

```bash
dragonbackup --store dragon_backups/world find 0f3b9c2e-1111-2222-3333-444455556666
dragonbackup --store dragon_backups/_environments/server find --ignore-case password
dragonbackup --store dragon_backups/_environments/server find --regex '/(home|Users)/[^/]+/'
```

`find` searches every chunk and file version the store holds, rebuilt as it was (also
versions no snapshot uses any more), and lists each one that holds the text: the chunk or
file, where in it (NBT paths, the file's name, or its bytes), and which snapshots use it.
A UUID is also found as Minecraft and mods store it in NBT (an int array, a pair of longs)
and in file names such as `playerdata/<uuid>.dat`. `--regex` takes a regular expression
instead (Java syntax), and `--ignore-case` works for both. It looks inside gzip files (old
logs) and zip files of any size (a zipped world, its region files chunk by chunk), but
not jars. `--json` prints the matches for scripts. It reads every
version, so it takes about as long as `verify --deep`.

## Patterns

`--path` (for `remove`, `move-private`, `move-main` and `restore-files`) and the rule
options (`--exclude`, `--include`, `--private` and the environment ones) take patterns
written as in a rule file, which uses the syntax of `.gitignore`. They are matched against
paths in the world or game folder, with `/` between folders on every system. A folder
always takes everything inside it:

| Pattern | Takes |
|---|---|
| `logs/` | every folder named `logs`, anywhere, with all it holds |
| `/logs/` | only the `logs` folder at the top |
| `logs` | every file or folder named `logs`, anywhere |
| `config/a.toml` | only that file: a `/` before the end ties a pattern to the top |
| `*.log` | files by name, anywhere (`**/` for any depth inside a path) |
| `!logs/keep.txt` | keeps a path an earlier pattern took |

Patterns apply in the order given, the last matching one deciding: `--path logs/ --path
'!logs/keep.txt'` keeps that file, but the other way round the `!` comes first and takes
nothing back. A leading `?` or `>` marks a rule in a rule file and is refused here (the
command already says what happens to the paths, and what was backed up through a link is
stored under the link's path); write `\?` or `\>` for a name that starts with one.

The finer points, for anyone writing patterns by script or porting them:

- **Case matters**, on every system: `Logs/` does not take `logs/`, even on Windows and
  macOS, whose folders ignore case.
- **`*` stays within one folder**, `**` crosses any number: `config/*.toml` takes
  `config/a.toml` but not `config/sub/b.toml`; `config/**/*.toml` takes both, as do
  `**/logs` (a `logs` anywhere) and `a/**/b` (`a/b` and `a/x/y/b`). `*` alone takes
  everything.
- **One character**: `?` (not `/`), `[abc]`, `[a-z]`, `[!x]` or `[^x]` (anything but `x`).
  POSIX classes such as `[[:alpha:]]` are not supported (they take nothing), and a `/`
  cannot be inside `[...]`: it ends a folder name there, so `[!/]log` takes nothing.
  `?` cannot come first on the command line (rule files use it as a mark): write a
  bracket such as `[!x]log` instead.
- **`\` makes the next character plain**: `x\[1].txt` for `x[1].txt` (without it, `[1]` is
  a choice of one character), `\*`, `\#`, `\!`, and `\ ` for a space at the end. A pattern
  ending in a lone `\` is not valid: refused on the command line, and in a rule file
  ignored with a warning in every backup until it is fixed.
- **Spaces** at the start and end are dropped, unless the last is written `\ `.
- **`#`** starts a comment in a rule file; on the command line a leading `#` is refused
  (write `\#`).
- **`!` reaches into folders**: unlike Git, `!` can take back a file inside a folder an
  earlier pattern took (`logs/` then `!logs/keep.txt`).
- **Rule files add marks** at the start of a line: `?` (back up privately), `!?` (in the
  store itself), `>` (back up through a link); `\?` and `\>` for names starting with those.

## Removing files from backups

```bash
dragonbackup --store dragon_backups/world remove --path 'playerdata/0f3b9c2e-*.dat' --dry-run
dragonbackup --store dragon_backups/world remove --path 'playerdata/0f3b9c2e-*.dat' --note "player asked"
dragonbackup --store dragon_backups/world remove --path DIM-1/ --snapshots 0-20
```

[Patterns](#patterns) are described above.

`--dry-run` lists every path a command would take, snapshot by snapshot.

`remove` takes the files and folders its patterns select (`DIM-1/` for a dimension's
region files, say) out of the chosen
snapshots, all of them unless `--snapshots` says otherwise (`latest`, `5`, `0-20`,
`3,7`). It then deletes every stored version of those paths that no snapshot names any
more. Where a version that stays was built on a deleted one (a diff of it), the deleted one
stays as an empty placeholder of its nearest kept ancestor in the diff tree and the one
built on it is computed again (no chain gets longer), so every snapshot still restores
exactly and the store stays small. Where no earlier version of a chunk or file is left,
its deleted first version keeps its place holding the first version left, stored whole. What is
deleted is overwritten in the database and its log, not just marked free. Each changed
snapshot records when paths were removed, how many, and `--note`, but not their names,
which may be what was private.

A version that a snapshot you did not choose still names stays. Try `--dry-run` first,
copy the store if you might want the data back, and run `find` afterwards to check. The
store's own logs (`private/logs/`) still name the removed paths. A backup that starts
meanwhile waits until removing is done, and `remove` refuses to start during a backup.

`remove`, `rewrite` and `delete` then compact the store, giving the freed space back to
the disk: the store is written anew beside the old one, which its progress line follows
(on an SSD, about a gigabyte a second). That needs free space on its disk about the size
of what the store holds; if there is less, they skip it with a warning (later backups reuse
the space). `--no-compact` skips it.

## Moving files into or out of the private part

```bash
dragonbackup --store dragon_backups/_environments/server move-private --path config/chatbridge.toml --dry-run
dragonbackup --store dragon_backups/world move-private --path 'data/somemod_players/'
dragonbackup --store dragon_backups/world move-main --path stats/
```

`move-private` moves the files and folders its patterns select (written as in a rules file)
from the store itself into its private part (`private/store`, see
[sharing backups](what-is-backed-up.md#sharing-backups)), in every snapshot that holds them; `move-main`
moves them back. It is for a file that should have been private but was backed up before a
`?` rule named it, or the other way round. Region files move whole.

Every snapshot restores exactly as before: the stored versions move as they are, without
being computed again. They are checked where they now are before anything is taken out of
the part they were in, which then loses them as with `remove` (overwritten, and compacted
if its disk has room; `--no-compact` skips that). Each changed snapshot records that paths
were moved, how many, and `--note`. Interrupted, the store stays consistent (at worst a file
is in both parts, with the same content), and running the same command again finishes the
job. A backup that starts meanwhile waits until it is done.

A chunk range backup lists the files and untouched region files of the snapshot it was
based on, and so shares that snapshot's private part. After a move it goes on sharing it
when it lists the same versions of what moved; only when it lists other ones (a region
file whose chunks the range changed, say) does it get a private part of its own, listing
what the shared one does plus its own versions. Either way no stored data is copied: a
private part only lists versions.

`move-private` is refused, before anything changes, when a path staying in the store
itself holds what is moving: a copy with the same content (also a small one stored on its
own), or a log renamed with lines added, which is stored built on the old name's version.
Moving one would leave the content in what a copy of the store without `private/` shares.
The refusal (and `--dry-run`) lists every such version; move those paths too, or add
`--leave-copies` to move anyway. A moved version stored built on a path that stays is then
stored whole where it goes (or as a reference to the same content there). Files are
compared, not region files' chunks, and empty files do not count. `move-main` is never
refused for this, since a copy left in the private part keeps nothing from anyone, but it
warns, listing such versions (their content is now in the store itself too), in case they
should go with it.

Later backups put each path where the rules say, so change them too: add a `?` rule after
`move-private`, or the next backup stores the file in the store itself again (its earlier
versions stay private). A store copied without `private/` whose snapshots name a private
part is refused.

### Putting everything where the rules say

```bash
dragonbackup --store dragon_backups/world apply-private-rules --last-backup-rules --dry-run
dragonbackup --store dragon_backups/world apply-private-rules --last-backup-rules --private 'data/somemod/'
dragonbackup --store dragon_backups/_environments/server apply-private-rules --rules config/dragonbackup/rules/environment-backup.txt
```

`apply-private-rules` moves every path a store holds to the part the rules choose, in every
snapshot: paths a `?` rule names into the private part, the others out of it, as
`move-private` and `move-main` do. It is for after a change of rules, so that earlier
backups follow them. The rules come in this order, the last matching one deciding,
whatever order the options are typed in, and at least one must be given:

- `--last-backup-rules`: the rules the latest snapshot was backed up with. Each backup
  records the rules it applied (the defaults of its version, the rule files, a world's own
  rules) in its private data, so this is exactly what that backup did.
- `--rules FILE` (repeatable): a rule file, such as `config/dragonbackup/rules/world-backup.txt`,
  in the order given, each from top to bottom. To repeat what the mods do, give the shared
  file first and a world's own `dragonbackup/rules/backup.txt` after it.
- `--private PATTERN` (repeatable): a path for the private part, as a `?` rule.

Without `--last-backup-rules`, this version's defaults for the store's kind come first. Only
`?` and `!?` rules matter; nothing is removed. Moving into the private part is refused when
copies would stay behind, as for `move-private`, unless `--leave-copies`. Later backups use
the rules they are given, so make the rule files say the same.

### A private part belongs to its store

Each store records an identity (a random number) when it is made, and its private part
takes the same one. A store made again beside an old `private/` folder (its `store.db` and
`snapshots/` deleted, say) would number its snapshots over the old private ones, so every
backup, restore and edit refuses a private part with another store's identity, naming it:
move `private/store` elsewhere or delete it. A private part from before identities takes
its store's.

## Deleting snapshots

```bash
dragonbackup --store dragon_backups/world delete 0-19 --dry-run
dragonbackup --store dragon_backups/world delete 3,7
```

`delete` removes whole snapshots and every stored version only they held, with
placeholders where a remaining snapshot's versions were built on them, as `remove` does.
Snapshot numbers are not used again. An environment snapshot that a world snapshot links
to is kept unless `--force`: delete the world snapshot first.

## Replacing a player's UUID, a name or a path

```bash
dragonbackup --store dragon_backups/world rewrite 0f3b9c2e-1111-2222-3333-444455556666 random
dragonbackup --store dragon_backups/_environments/server rewrite Alex --random --ignore-case
dragonbackup --store dragon_backups/_environments/server rewrite --regex '(/home/)[^/]+/' '$1someone/'
```

`rewrite OLD NEW` replaces OLD in every chunk and file version the store holds, also
versions no snapshot uses. A UUID is replaced by another (`random` picks one, and `--json`
prints it) in every form `find` finds it, keeping the form it was written in, and in file
names: `playerdata/<old>.dat` becomes `playerdata/<new>.dat`. Anything else is a text (or
with `--regex` a regular expression, whose groups NEW may name as `$1`), replaced in NBT
strings and keys, file names, and other files' text, also inside gzip and zip files (a
zipped world, its region files' chunks included).
`--random` puts a random text of the same shape in place of each distinct match (letters
by letters of the same case, digits by digits), the same one everywhere, so a name or a
path made anonymous stays one name or path. Unlike `remove`, the player's pets, items and
other data stay in the world, no longer tied to them.

The rewritten versions keep their numbers and are stored as diffs where one is exact, so
snapshots stay small and keep pointing at them. Each snapshot that names a rewritten
version records which files and chunks changed, so validating it against its world leaves
those out, and the next backup reads those region files again, so a world that still holds
OLD is backed up as it is. The old bytes are overwritten, as with `remove`. `find OLD`
should find nothing afterwards; the store's own logs still name OLD.

## Restoring

### A whole world

```bash
dragonbackup --store dragon_backups/world restore 42 restored-world
```

restores snapshot 42 into the new folder `restored-world`. To use it, stop the server (or
close the world), move the old world folder away and put the restored one in its place.
If the restore fails (an incomplete snapshot, a full disk), what it wrote into a new or
empty folder is moved to `restored-world.incomplete` (then `.incomplete-2`, ...), so it is
not taken for the restored world; a folder that held files before is left as it is. The
same goes for `restore-files`.
`--restore-environment` also restores the environment snapshot made with it, into a
folder next to the restored world. An environment holds mods and scripts, which run when
the game starts, so restoring one (this way, or from an environment store) needs
`--confirm` too: without it the command stops with a warning before writing anything, as
the in-game restore asks for `/dragonbackup restore confirm`. A snapshot with symbolic links that
point outside the restored folder is refused unless `--outside-links ignore` restores it
without them or `--outside-links on` makes them again too (only for your own backups; see
[the guide](what-is-backed-up.md#leaving-more-out)). (The in-game `/dragonbackup restore` does all of this
for you, with a backup of the current world first.)

Restores keep space free as backups do: with less free on the output's disk than the
snapshot restores to plus 1 GB (or a tenth of that, if more), a restore is refused before
writing anything, and one that would leave less stops part way. `--keep-free` sets another
amount (0: none), for `restore`, `restore-files` and `restore-chunks` (which needs only the
1 GB, as it rewrites a few region files).

### Restoring single files

`restore-files` restores only the files you name, keeping their folders:

```bash
# A player's inventory and position (playerdata/<their UUID>.dat), from the world's store
dragonbackup --store dragon_backups/world restore-files 42 out --path 'playerdata/<uuid>.dat'

# Every config file, from the environment store
dragonbackup --store dragon_backups/_environments/mc restore-files latest out --path config/

# All advancement files
dragonbackup --store dragon_backups/world restore-files 42 out --path 'advancements/*.json'
```

`--path` takes a file, a folder (everything in it) or a [pattern](#patterns), relative to
the world or game folder, and can be given several times: `/level.dat` is only the world's
own, while `level.dat` would also take a copy's further down. World files are in
the world's store; mods, configs and other game files in the environment store. Then
copy the files from `out` into place while the server is stopped (or the world closed).

### Part of a world

```bash
dragonbackup --store dragon_backups/world restore-chunks 42 world --blocks --from -200,-200 --to 150,120 --dry-run
dragonbackup --store dragon_backups/world restore-chunks 42 world --blocks --from -200,-200 --to 150,120
```

puts back the chunks between two corners into the world folder, in place, and leaves the
rest as it is now. Stop the server (or close the world) first. `--blocks` takes block
coordinates (as on the F3 screen) instead of chunk coordinates, `--dimension` picks
`the_nether`, `the_end` or a modded dimension, and `--dry-run` only reports. The region
files it changes are copied to `world.chunk-restore-backup-<time>/` first. A dimension the
rules made private is restored from the store's private part.

A snapshot made by a chunk range backup (below) restores whole as the snapshot before it
with the range's chunks from it; `restore-chunks` puts back only its chunks (it warns when
asked for chunks outside them).

## Backing up without the mod

```bash
dragonbackup --store backups/survival backup /srv/survival/world --environment /srv/survival
```

backs up a world folder (and its game folder) the way the mods do, for example a vanilla
server's, from a script. Back up a world nothing is writing to: stop the server, or run
`save-off` and `save-all flush` first and `save-on` after. `--no-environment` backs up
only the world. The same ignore rules apply ([what is backed up](what-is-backed-up.md)).
`--note` keeps a note with the snapshot.

Like the mods' backups, it keeps 1 GB (or a tenth of what it backs up, if more) free on the
store's disk: it refuses to start with less free, and stops before leaving less, making no
snapshot ([when the disk is nearly full](storage.md#when-the-disk-is-nearly-full)).
`--keep-free 5GB` keeps another amount, and `--keep-free 0` none. If the disk fills
anyway, the backup stops the same way and says the disk is full, with how much is free.

### Rule order

When several rules match a path, the last one decides. `backup` (and `import`) apply, in
this order:

1. the built-in defaults for a world or a game folder;
2. `--policy-file` (the mods pass their shared `world-backup.txt` or
   `environment-backup.txt` here);
3. the folder's own rules: `.dragonbackupignore` (from early development versions), then
   `dragonbackup/rules/backup.txt`, each from top to bottom;
4. every `--exclude`, then every `--include` (a `!` rule), then every `--private` (a `?`
   rule), in the order given within each kind.

The kinds keep this order however the options are typed: `--private logs/ --exclude logs/`
still backs logs up privately, since `--private` comes last. Options come after every
rule file, so `--exclude` leaves a path out even where a rule file takes it back with `!`
or backs it up privately. The store itself is always left out, as are the four names in
[what is backed up](what-is-backed-up.md). `--environment-exclude`,
`--environment-include`, `--environment-private` and `--environment-policy-file` work the
same way for the game folder. Patterns given as options are [patterns](#patterns) without
rule-file marks: a leading `?` or `>` is refused (`--private` is for the first; links to
follow go in a rule file).

```bash
dragonbackup --store backups/survival backup /srv/survival/world --blocks --from -200,-200 --to 150,120
```

backs up only the chunks between two corners (a chunk range backup, as
`/dragonbackup start chunks` makes): the snapshot lists the rest of the world as the
snapshot before it had it. `--dimension` works as for `restore-chunks`.

## Importing old backups

`import` turns backups you already have (folders of world copies, zip and other archives,
or links to them) into one store, oldest first. Every snapshot is checked against its
source before the next one starts, and the store takes a fraction of the space of the
copies: in one real import, 431 copies of a modded server's world (2,380 GiB in all)
became a 6.9 GiB store
([details](java-engine.md#six-years-of-a-modded-server)).

```bash
dragonbackup --store imported/survival import /backups/*/world
dragonbackup --store imported/survival import /backups/*/server/world --environments /backups/*/server
dragonbackup --store imported/survival import --sources-file links.txt --restore-check --report import.jsonl
```

- **Sources:**
  - world folders, or folders holding one (a server folder);
  - archives (`.zip`, `.tar`, `.tar.gz` read directly; `.7z`, `.rar`, `.tar.xz` and others
    through the system's `tar` or 7-Zip);
  - `http(s)` links to either;
  - `--sources-file` lists one per line (`#` starts a comment).
- **Finding the world:** the world is the shallowest folder holding `level.dat` (or only
  `level.dat_old`, as a copy made while the game was writing `level.dat` again has); if several
  are equally shallow (a Bukkit server's `world`, `world_nether`, ...), `--world PATH`
  picks one, and the others are imported into their own stores.
- **Environments** (the game folder around a world: mods, configs, server files):
  - `--environments ENV...` lists environment sources (folders, archives or links) that
    pair with the world sources by position: the first with the first world, and so on.
    It takes every value up to the next option, so it comes after the worlds. `-` (or an
    empty value) stands for no environment at that position, and `-` among the worlds
    for an environment without a world. Environments and worlds left over on either side
    are imported on their own. `--environment-sources-file` lists them one per line, with
    `-` or an empty line for a gap.
  - `--environment ENV` (repeatable) adds an environment imported on its own.
  - An environment naming the same folder or archive as its world is that folder (or the
    archive's single top-level folder), without the world. Environment snapshots go to
    `_environments/<name>` next to the store (or `--environment-store`), named after the
    first environment folder (or `--environment-name`), as `backup --environment` does,
    and a paired one is linked to its world snapshot.
  - Their ignore rules are those of environment backups, changed with
    `--environment-exclude`, `--environment-include`, `--environment-policy-file` and each
    folder's own `dragonbackup/rules/backup.txt`; the store and the import's own files are left out.
  - Imported snapshots do not record the source as the place to restore the environment to,
    so an in-game restore never writes into an archive.
- **Order** (`--sort`):
  - `saved` (the default) orders by when the game last saved each world (`LastPlayed` in
    its `level.dat`), read without extracting: folders, `.zip`, `.tar` and `.tar.gz` files
    in place, and `.zip` links from servers that send byte ranges (only the zip's directory
    and `level.dat` are fetched). Other sources (other archives or links) need
    `--sort given`. An environment without a world sorts by its newest file.
  - Region files can change without `level.dat` being saved (chunks saved as they unload
    between autosaves, a server stopped without saving), so worlds with the same
    `LastPlayed` are ordered by the newest chunk save time in their region files (not read
    from links), then by their newest file's modification time, then as given. Tied worlds
    with different contents that only the given order could place get a warning.
  - `given` keeps the order given.
  - A world saved earlier than the one before it gets a warning.
- **Snapshots:** each is named after its source's file or folder name without the archive
  suffix (`Backup-world-2021-12-3` for `.../Backup-world-2021-12-3.zip`); sources that share
  a name also get the folders where their paths differ, with the folders they share after
  that shown as `...` (`monthly.2/.../world` for `/backups/monthly.2/srv/world`). Each is
  dated when its world was saved, not when it was imported. A source identical to the one
  before it is reported as `unchanged` and costs only a few kilobytes.
- **Checks:**
  - Each snapshot is validated against its source before the next one starts (the check
    the mods run after every backup).
  - `--restore-check` also restores it in memory and compares every file with the
    source, region files chunk by chunk, byte for byte; nothing is written to disk.
    Region files and files whose entries are the same as in the previous snapshot, which
    passed this check, are not restored again: validation has already matched them to
    the same hashes.
  - At the end, `verify all --deep` checks the whole store (and the environment store).
  - The first failure stops the import with exit status 1, and a failed download is kept.
  - Sources that cannot be read, such as an empty file, are listed with the reason before
    anything is imported (with `--sort given`, when their turn comes). `--skip-unreadable`
    imports the rest instead and lists them as warnings and in the report (`"skipped"`);
    when only one source of a world and environment pair cannot be read, the other is still
    imported on its own.
- **Cut-off zips:** a zip copied while it was still being written ends early. Everything
  in it before the cut is whole, and is imported as a partial snapshot, named `Partial:
  cut-off zip (...)`. What the zip lost is listed as it was in the snapshot before (as a
  [chunk range backup](java-engine.md#chunk-range-backups) lists the rest of the world), so the next
  snapshot is stored as small as usual; a region file the cut falls in keeps its whole
  chunks. Nothing tells a file the zip lost from one deleted since, so a partial snapshot is
  not restored unless you ask (`restore --allow-partial`; never in game), and the store's
  log lists exactly what the zip held. `restore-files` restores its files one by one. What
  was read of any other file the cut falls in is kept as `.dragonbackup-partial/<path>`,
  restored only by `restore-files --path /.dragonbackup-partial/`. `--no-partial` treats
  cut-off zips as unreadable instead.
- **Warnings:** paths the ignore rules leave out (a mod's `backup/` folder, for example),
  sources out of order or tied, and damaged region files (kept as ordinary files, see
  [validation](validation.md)) go to the terminal and the store's log. `--exclude`,
  `--include`, `--policy-file` and each world's own `dragonbackup/rules/backup.txt` change
  the rules as for `backup`.
- **Files:**
  - Local sources are only read.
  - Downloads and extracted copies go to `--temp-base` (by default
    `.<store name>-import` next to the store) and are deleted once their snapshot is valid.
- **Resuming:** running the same command again skips sources already imported, so an
  interrupted import continues where it stopped.
- **Report:** `--report` appends one JSON line per snapshot (sizes, timings, ignored
  paths, backup statistics, and the environment snapshot's).

## Moving stores between computers

A store is an ordinary folder: copy it whole (while no backup is running) and point
`--store` or the mod's `backupStore` at the copy. Its `private` folder holds this
computer's paths, who made each backup and the private part of the backups (see
[sharing backups](what-is-backed-up.md#sharing-backups)); a copy without it still restores, without
the private files. Stores work the same on Windows, macOS
and Linux, and can move between them. One limit: Windows cannot hold some file names that
Linux and macOS allow (names containing `<>:"|?*`, ending in a dot or space, or device
names such as `aux.txt`). Restoring on Windows a store made elsewhere skips such files,
names each one, and reports the restore as failed; restore those on Linux or macOS.

## Exit status

`0` success, `1` failure (with the reason on the terminal), `2` a usage error (or, for
the mods' `mod-backup`, a validation failure), `3` `restore-chunks` refused chunks
(see `help restore-chunks`). Errors are printed even with `-q`.
