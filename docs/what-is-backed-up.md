# What is backed up

This page explains what Dragon Backup backs up and what it leaves out, and how to change
that with rules. It also covers the private section of your backups, which keeps personal
details out of sight, and what to think about before you share your backups or restore
someone else's.

## Worlds and the game folder

Dragon Backup makes two kinds of backup, each kept in its own store:

- **World backups** hold the whole world folder: every dimension, player data, maps,
  advancements, and data that mods keep in the world.
- **Environment backups** hold the game folder (the server folder on a server) without its
  worlds: `mods/`, `config/`, resource packs, shader packs, scripts, `server.properties`,
  whitelists and so on. "Environment" is the name for this throughout Dragon Backup.

`/dragonbackup start` makes one of each. Their backups are numbered separately, and a world
restore can bring back the game folder from the same time.

## What is left out by default

Both kinds leave out other backup folders (`backup/`, `backups/`) and Dragon Backup's own
backups. World backups also leave out the distant terrain that some mods draw from the world and
can draw again:

- Distant Horizons' databases (`DistantHorizons.sqlite` in each dimension's `data/` folder);
- Voxy's (the `voxy/` folder of a world, and `voxyserver/`).

These files are large, and most of their content is written again whenever the world changes, so
they would take more space than the rest of the backups. A restore keeps the ones the world has
now. The mods correct a place in them when its chunks load, so distant terrain can look newer
than the restored world until then. If the world folder was lost, Distant Horizons generates the
terrain again as you play, and Voxy's `/voxy import current` command reads it from the world's chunks. To
back these files up anyway, add `!DistantHorizons.sqlite*` or `!/voxy/` to
`world-backup.txt` ([below](#leaving-more-out)).

Environment backups also leave out what has a backup of its own or is rebuilt:

- the worlds (`saves/`, and a server's world folders);
- a launcher's download cache at the top of the game folder (`cache/`: copies of the pack's
  mods and of the game);
- the game's sounds and languages where the official launcher keeps them
  (`assets/objects/`), and the launcher's own program (`launcher/`), which it downloads
  again;
- the Feather client's download cache (`feather/cache/`);
- CoreTweaks' class caches (`coretweaks/cache/`);
- the backup engine Dragon Backup unpacks from its jar (`config/dragonbackup/cli/`); the
  Dragon Backup jar in `mods/` is backed up like any mod;
- Xaero's World Map's rendered map (the `cache*` folders under `xaero/world-map/`), which it
  draws again from the world. Its maps of servers (region zips) are kept;
- the pictures web map plugins draw of the worlds: dynmap's, squaremap's and Pl3xMap's
  `web/tiles/`, and BlueMap's `bluemap/web/maps/`. Their settings and markers are kept. If the
  server folder was lost, BlueMap draws its maps again on its own, and the others when told to
  (`/dynmap fullrender`, for example);
- the terrain that Distant Horizons, Voxy and Bobby keep of servers you play on
  (`Distant_Horizons_server_data/`, `.voxy/` and `.bobby/`): it can take gigabytes, and the mods
  collect it again as you play there. If the server is gone, it cannot be replaced; to back it up,
  add `!/.bobby/`, for example, to `environment-backup.txt` ([below](#leaving-more-out));
- the mods Fabric Loader unpacks at start (`.fabric/processedMods/`, `.fabric/remappedJars/`),
  and `.mixin.out/`.

Other folders named `cache` are backed up, as some hold what cannot be made again, such as
JourneyMap's and VoxelMap's explored maps.

**Saved logins** are left out too: files and folders whose name says not to send or share
them (`DO_NOT_SEND`, `DO_NOT_SHARE`), as account-switcher mods name theirs; the official
launcher's files at the top of the game folder (`launcher_*`: its accounts and tokens, and
`launcher_profiles.json`, where older launchers kept them; `webcache/` and `webcache2/`: its
browser's data, with cookies; `clientId.txt`, `clientId_v2.txt` and
`treatment_tags.json`); the Feather client's
browser data (`feather/cef_cache/`); and saved logins of account mods (`.ReAuth.cfg`,
`config/oauth.cfg`). A restore leaves the current ones as they are; if
the game folder is lost, the launcher makes its list of installations again with its
defaults. Mods can keep other secrets, such as tokens or passwords in their configs, which
backups cannot recognize: leave those out with a [rule](#leaving-more-out) if the backups may
be shared.

**Some names are never backed up**, whatever the rules say: `session.lock` (the game's lock,
rewritten whenever a world opens, and unreadable on Windows while the game runs),
`.DS_Store`, `Thumbs.db` and `desktop.ini` (folder views macOS and Windows keep and
recreate), and names starting with `._` (where macOS keeps a file's extended attributes on
some drives).

A world found anywhere else in the game folder, such as an old copy, is backed up with the
environment, and operators get a warning naming it, so it can be left out with a rule.

## Leaving more out

Rules are lines in plain text files, which Dragon Backup creates with explanations and the
defaults listed:

| File | Applies to |
|---|---|
| `config/dragonbackup/rules/world-backup.txt` | Every world's backups |
| `config/dragonbackup/rules/environment-backup.txt` | Environment backups |
| `<world>/dragonbackup/rules/backup.txt` | That world's backups, after `world-backup.txt` |

On Bukkit servers the first two are in `plugins/DragonBackup/rules/`. A world's own rules are
backed up with it, so they travel with the world. On Bukkit each world folder (`world`,
`world_nether`, ...) may have its own, read when it exists; the plugin creates it only in the
main world.

Rules use the syntax of `.gitignore` files: one pattern per line.

| Rule | Means |
|---|---|
| `cache/` | Leave out every folder named `cache`, anywhere |
| `/logs/` | Leave out `logs/` at the top only |
| `*.zip` | Leave out files by name |
| `!backups/keep-me.txt` | Back up this, even though an earlier rule leaves it out |
| `?config/chatmod/history/` | Back this up in the [private section](#the-private-section) |
| `!?path` | Back this up in the store itself, even though an earlier rule makes it private |
| `>region` | Back up what this symbolic link leads to ([links](#symbolic-links)) |
| `# text` | A comment |

**The last matching rule decides.** A backup applies the built-in defaults, then the shared
file, then the world's own `backup.txt`, each from top to bottom, so a `!` or `?` rule only
overrides the rules before it. For example, `?logs/` near the top and `logs/` further down
leave logs out altogether; the other way round, they are backed up privately. Unlike in Git,
a `!` rule can take back a file inside a folder an earlier rule leaves out. A `!` rule after
a `?` rule takes the path back without changing which section it goes to, and a name that
really starts with `?` is written `\?`. (The command-line tool adds its own options after
these: [rule order](command-line.md#rule-order).)

```gitignore
# Old world copies and archives kept in the server folder
old-worlds/
*.zip

# A mod's cache that rebuilds itself
config/somemod/cache/

# Keep this file even though another rule leaves its folder out
!backups/keep-me.txt

# Back up a mod's chat history, but in the private section
?config/chatmod/history/
```

## What restores keep

A restore puts back what the backup holds, and leaves alone what backups leave out: the
current files are kept. When a whole folder is left out of backups (a mod's own `backups/`
folder, for example), the restored world gets the current folder as it is. If an older backup
does hold a copy of that folder, the current one replaces it, so old and new files are never
mixed.

Restore rules change that, in `config/dragonbackup/rules/world-restore.txt` (and a world's
own `<world>/dragonbackup/rules/restore.txt`) and `environment-restore.txt`:

- a plain rule keeps the current path even though backups hold it;
- a `!` rule, such as `!mods/somemod/cache/`, drops a path backups leave out instead of
  keeping it.

The last matching rule decides here too: the defaults, then the shared file, then the
world's own `restore.txt`. By default restores drop temporary copies, CoreTweaks' class caches
(built for the mods they came from) and Xaero's World Map's rendered map (which would show
the worlds as they were), and keep the backup stores, other mods' backup folders, saved
logins, Dragon Backup's settings and permission levels, a world's `dragonbackup/` folder (its
rules and levels), and, for environment restores, every world. Dragon Backup's settings are
backed up, so older ones can be looked at, but a restore keeps the current ones.

## The private section

Each store has a `private/` folder holding what is not needed to restore the world but is
best not shared:

- the folders on this computer each backup came from (which often name your account), who
  asked for each backup, and where imported backups were downloaded from;
- the store's logs;
- the private section of the backups (`private/store`): the files `?` rules choose.

By default the private section takes what a world or game folder works without that names
players, holds their addresses or describes this computer:

- logs anywhere (`*.log`, `logs/`, `crash-reports/`);
- in a world: each player's file, advancements and statistics;
- in the game folder: the lists of players who joined, operators, the whitelist and bans;
  the client's server list, command history and screenshots; map mods' maps and waypoints of
  servers; Essentials' and AuthMe's player data; Dragon Backup's own settings (which can name
  folders by full path); what some launchers record there about the instance, which can name
  an account, folders by full path and the instance's ID (`instance.json` from ATLauncher and
  the FTB App, `minecraftinstance.json` and `.curseclient` from the CurseForge app);
  `allowed_symlinks.txt`, which names folders too; Finder aliases (which hold full paths) and symbolic links.

These are backed up and restored like the rest. A store copied without `private/` restores
the same, without the private files (a restore says they are missing).

## Symbolic links

Symbolic links (and Windows junctions) are backed up as links, not followed: what a link
leads to is not in the backup. Each backup with links names them in its log, and operators
see a link in chat when it first appears or changes, with a rule that would back up what it
leads to, so a folder kept elsewhere through a link (a world's `region/` on another drive,
say) is noticed. Links are kept in the private
section, since they often name folders by full path.

**Restoring links.** A restore makes a link again if it leads inside the restored folder.
Links leading elsewhere need a choice, since a link from someone else's store could point
the game at any file, which it would then write into. By default a restore of a backup with
such links is refused before anything changes, naming them. Set `restoreOutsideLinks` in the
[settings](settings.md) to `"ignore"` to restore without them (named in the log, to make
again by hand), or, for your own backups, to `"on"` to make them again. Windows makes links
only in developer mode or for an administrator; a junction comes back as a link.

**A world folder that is a link** (such as `saves/World` leading to another drive) is
neither backed up nor restored unless you allow it: a link that came with a world or pack
from someone else could lead anywhere, and a restore would move aside the folder it leads
to. If you made the link yourself, set `linkedWorlds` and restart: `"backup"` backs the world
up through the link; `"on"` also restores into the folder the link leads to, and the link
stays. A world restored together with the game folder (`restore 42 17`) is refused
either way; restore the two one at a time. Chunk restores are not refused.

**Backing up through a link.** To back up what a link leads to, name the link in a rule
starting with `>` in `world-backup.txt` or `environment-backup.txt` (not in a world's own
rules, where it is ignored with a warning, since a world from someone else brings those):
`>region` for a world whose `region/` is on a faster drive, `>/mods` for a game folder whose
mods are shared with another. What the link leads to is then backed up as if it were in the
link's place. By default a restore puts a new folder (or file) in the link's place: the link
is gone after the restore, and what it led to is left as it was. If you made the link
yourself, set `restoreThroughLinks` to `true`: a restore then restores what the link leads
to, and the link stays. What it led to before is kept beside it until the second backup
after. Minecraft 1.20 and later open a world with a link in it only if `allowed_symlinks.txt`
in the game folder names where it leads, such as `[prefix]D:/fast/region`. A link that leads
to a folder holding it, to a folder already backed up through another link, or nowhere,
stays a link, and the backup's warnings say why.

**Links that launchers make.** Some launchers fill a game folder with links, so a backup of
it holds little until you add rules:

- **Prism Launcher** can copy an instance with links. With symbolic links and "Link files
  recursively", every file is a link, worlds included unless "Don't link saves" is ticked.
  Add the rule `>*` (every link) to `environment-backup.txt`, and to `world-backup.txt` if
  the worlds are linked too. Without "Link files recursively" the whole game folder is one
  link, which is backed up without a rule; both instances then share everything, so a
  restore changes both. Copies made with hard links or clones need nothing: they are backed
  up as ordinary files, and a restore does not change the other instance.
- **Dawn** (which replaced Feather) has Auto Sync. Profiles using it share one game folder,
  but each keeps its own mods, resource packs and shader packs elsewhere. Worlds and configs
  are backed up as usual. On Windows, Dawn may show those mods and packs only to the game
  itself. The backup then holds an empty `mods/` folder, no warning appears, and no rule can
  add them. On macOS and Linux they are links while the game runs, so you can add the rules
  `>/mods`, `>/resourcepacks` and `>/shaderpacks` to `environment-backup.txt`. To have a
  profile's mods in its backups on any system, turn Auto Sync off for it. Dawn also removes
  `mods/`, `resourcepacks/`, `shaderpacks/`, `options.txt` and `optionsshaders.txt` from the
  shared folder each time the game closes, and keeps the profile's own. A restore of the game
  folder made in the game leaves these alone, as Dawn may refuse to start the game (saying
  that another Auto Sync profile is already open) while they are in the shared folder. If
  that happens, close the game and move them out of the shared folder.
- **The Modrinth app** copies mods into each instance (some earlier versions used hard
  links), so it needs nothing.

Nothing Dragon Backup deletes or moves follows a link: deleting a folder with a junction in
it removes the junction, never what it leads to.

**macOS Finder aliases** are small files only Finder can follow; they are backed up as files,
with the flag that marks them as aliases, so Finder still shows a restored one as an alias.

## Times, permissions and empty folders

Backups keep each file's modification time and permission bits (such as a server script
being executable), and restores set them again. Empty folders are kept too. Other
attributes are not kept: on macOS Finder tags and colors and download quarantine flags, on
Windows alternate data streams (such as the mark on a downloaded file), and ownership and
access lists.

## Personal data in backups

Backups keep what the world and the game folder hold about people, and keep it until you
remove it, since no backup is ever deleted automatically:

- **Names and UUIDs** of everyone who joined: the lists of players, operators, the whitelist
  and bans, and in the world itself the owners of pets, signs, books and mods' records.
- **What players did and where:** each player's file (inventory, position), statistics and
  advancements, and from backup times and logs, when they played.
- **Addresses, chat and commands:** a server's logs record each player's address, everything
  said in chat and every command typed, including `/login` passwords on offline-mode servers
  with a login plugin; the ban list holds banned addresses.
- **About this computer:** the folders each backup came from, and who asked for each backup
  (always recorded; `showInitiator` only hides the name from `info`). Notes are whatever was
  typed.
- **Login sessions in crash logs:** when Java itself crashes it writes `hs_err_pid<n>.log`
  into the game folder, with the command the game was started with. On a client that
  includes the account name and an access token that signs in as that account until it
  expires (usually within a day). These are logs, so they go to the private section; never
  share `private/` or a copy of the game folder with them in it.

Most of this goes to the [private section](#the-private-section); a world's chunks and
`level.dat` stay in the store itself.

If you run a server, these backups are personal data you keep, and privacy laws (such as the
GDPR in Europe) may give players a right to know what you keep and to have it deleted. Tell
players that the server keeps backups, and for how long. To keep less:

- leave out what you do not need, with rules in `environment-backup.txt`: `logs/` and
  `*.log` leave out the logs (chat, commands and addresses), `crash-reports/` the crash
  reports;
- when a player asks to be deleted, the [command-line tool](command-line.md#finding-a-players-data-or-a-secret)
  finds every backed-up version that holds their UUID or name (`find`), takes their files
  out of every backup (`remove`) and replaces their UUID or name everywhere else (`rewrite`).
  A store's own logs and copies of stores elsewhere are not changed by them;
- delete old backups you no longer need (`delete`), or a whole store.

## Sharing backups

To give someone a world's history, copy its store without `private/`. It restores the same,
without the private files, and the links between a world's backups and the game folder's
backups still work if you share both stores in the same layout. What a backup holds is still
yours to judge:

- **A world's chunks and `level.dat` stay in the store itself**, and can hold players'
  names and UUIDs: the owners of pets, what players wrote on signs, in books and on items,
  and mods' own records. A singleplayer world keeps its player (inventory, position) in
  `level.dat`. `rewrite` can replace them before sharing.
- **Environment backups are not for sharing.** Besides mods and configs, they hold whatever
  mods keep in their configs, such as tokens or passwords, and `server.properties` (with an
  RCON password, if one is set). Saved logins are left out by default, but no rule can
  recognize every secret.

The [command-line tool](command-line.md#removing-files-from-backups) can take files out of
every backup (`remove`), replace a player's UUID or name (`rewrite`), and move files backed
up before a `?` rule named them into the private section (`move-private`, `apply-private-rules`).

## Safety

A restore puts back exactly what was backed up, programs included:

- **A restore of the game folder brings back its mods and resource packs as they were.** A
  mod or pack you removed since, for example because it turned out to be unsafe, comes back
  with it. Check `mods/` after such a restore.
- **Restore someone else's backups as you would install their modpack or world.** An
  environment backup holds mods and scripts, programs that run with your account's rights
  when the game starts: restore one only from a source you would trust with a modpack. A
  world can hold data packs (which run game commands) and chunks or items made to crash or
  lag the game, and old Minecraft versions have known security flaws in reading such data.
  Open a world from elsewhere on an up-to-date version where you can.
- **Dragon Backup runs on the game's own Java.** Keeping Java up to date is up to you or
  your launcher; the backup engine is a separate process started with that same Java.

Dragon Backup checks that a store is undamaged and that a restore stays inside its folder,
but it cannot tell whether what someone backed up is safe.
