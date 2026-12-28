"""Reads the trees and the table of docs/files.md, so that tests can check that every file
Dragon Backup leaves in a game folder is one the page names, and that it leaves none beside it.

    undocumented(game_folder, layout, worlds=..., backup_root=..., allow=...)

lists what is not: the paths in Dragon Backup's own places (its settings folder, the backup
folder and each store in it, each world's dragonbackup/ folder, the game folder's entries
named after it, what restores keep in it, and anything beside it) that no line of the page
matches. The game tests call it after their backups and restores (assert_documented), so the
page cannot fall behind what the mods write.

A folder in a tree with nothing listed under it must be named below: a store (its contents
are the "Inside a store" tree), a folder of environment stores, or a folder whose contents
the page leaves open (OPAQUE), so that no folder passes unchecked by accident.
"""
import re
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
DOC = REPO / 'docs' / 'files.md'

# Trees of the page, by the title of their section.
SECTIONS = {
    'singleplayer': 'Singleplayer',
    'bukkit': 'Bukkit, Spigot and Paper',
    'store': 'Inside a store',
    'outside': 'When backupStore is a path outside the game folder',
    'mirror': 'Mirrors',
}
# Folders the trees list nothing in, by layout and path as written (from the tree's root):
# whose contents are a store's,
STORES = {('singleplayer', 'dragon_backups/<world>/'), ('singleplayer', 'dragon_backups/_environments/<game folder>/'),
          ('bukkit', 'dragon_backups/world/'), ('bukkit', 'dragon_backups/world_nether/'), ('bukkit', 'dragon_backups/...'),
          ('bukkit', 'dragon_backups/_environments/<server folder>/'), ('store', 'private/store/'), ('outside', '<world>/'),
          ('mirror', '<world>/'), ('mirror', '_environments/<game folder>/')}
# that hold environment stores, one per game folder,
ENVIRONMENTS = {('outside', '_environments/')}
# that hold short-lived copies, as the singleplayer tree's .temp-copies/ lists,
TEMP_COPIES = {('bukkit', 'dragon_backups/.temp-copies/'), ('outside', '.temp-copies/')}
# that are world folders (Bukkit's: their dragonbackup/ files are named after the tree),
WORLDS = {('bukkit', 'world/'), ('bukkit', 'world_nether/'), ('bukkit', 'world_the_end/'), ('bukkit', '<plugin worlds>/')}
# and whose contents the page leaves open (short-lived, or the mod's own working files).
TEMP = 'dragon_backups/.temp-copies/'
SESSION = TEMP + 'restore-sessions/dragonbackup_restore_<time>/'
OPAQUE = {('singleplayer', 'saves/.dragonbackup-restore-sessions/'), ('singleplayer', '.dragonbackup-restore-sessions/'), ('bukkit', '.dragonbackup-restore-sessions/'),
          ('singleplayer', TEMP + 'dragonbackup_<time>_<n>/<world>/'), ('singleplayer', TEMP + 'dragonbackup_<time>_<n>/worlds/'),
          ('singleplayer', SESSION + '<world>/'), ('singleplayer', SESSION + 'rollback/'),
          ('singleplayer', SESSION + 'rollback-chunks/'), ('bukkit', 'plugins/DragonBackup/rules/')}
RESTORES = '.dragonbackup-restore-sessions'
TREE_CHARS = '│├└─ '


def section(text: str, title: str) -> str:
    m = re.search(rf'^## {re.escape(title)}\n(.*?)(?=^## |\Z)', text, re.S | re.M)
    if not m:
        raise ValueError(f'files.md has no section "{title}"')
    return m.group(1)


def tree(body: str):
    """[(depth, name as written, [alternatives])] of the section's first text block, its
    root (depth 0) first; lines holding only a description are left out."""
    block = re.search(r'```text\n(.*?)```', body, re.S).group(1)
    out = []
    for line in block.splitlines():
        start = len(line) - len(line.lstrip(TREE_CHARS))
        rest = line[start:]
        if not rest or start and '─' not in line[:start]:
            continue  # a description going on from the line before
        name = re.split(r'\s{2,}', rest, maxsplit=1)[0].strip()
        out.append((start // 4, name, [a.strip() for a in name.split(', ')]))
    return out


def regex(name: str, names: dict = None) -> str:
    """A name as written, as a regular expression: placeholders <...> and "..." stand for any
    name, but those names gives ({"world": [...], "game folder": [...]}) for these only."""
    if name == '...':
        return '[^/]+/'
    names = names or {}

    def placeholder(p):
        known = names.get(p[1:-1])
        return '(?:' + '|'.join(map(re.escape, known)) + ')' if known else '[^/]+'
    parts = re.split(r'(<[^>]*>)', name)
    return ''.join(placeholder(p) if p.startswith('<') else re.escape(p) for p in parts)


def parents(parent: str, written: str, kind: str = 'dir', names: dict = None) -> list:
    """The folders of a name written as a path (config/dragonbackup/, payloads/x.gz)."""
    return [(parent + regex(written[:m.start() + 1], names), kind) for m in re.finditer(r'/(?=.)', written.rstrip('/'))]


def rules(layout: str, text: str = None, names: dict = None) -> list:
    """[(regex of a path relative to the layout's root, kind)]: kind "file", "dir", "store",
    "environments", "world" or "opaque". Folders end in /."""
    text = DOC.read_text(encoding='utf-8') if text is None else text
    if layout == 'server':
        out = [(re.sub(r'^saves/', '', r), k) for r, k in rules('singleplayer', text, names) if r != 'saves/']
        for path in re.findall(r'`(config/dragonbackup/[^`]+)`', section(text, 'Servers (Fabric, Forge, NeoForge)')):
            out.append((regex(path, names), 'file'))
        return out
    entries = tree(section(text, SECTIONS[layout]))
    out = []
    stack = []  # (depth, regex of the folder, the folder as written)
    for i, (depth, name, alternatives) in enumerate(entries):
        if depth == 0:
            continue
        while stack and stack[-1][0] >= depth:
            stack.pop()
        parent, written = (stack[-1][1], stack[-1][2]) if stack else ('', '')
        children = i + 1 < len(entries) and entries[i + 1][0] > depth
        folders = []
        for alt in alternatives:
            path = parent + regex(alt, names)
            out += parents(parent, alt, names=names)
            if not alt.endswith('/') and alt != '...':
                out.append((path, 'file'))
                continue
            folders.append(path)
            key = (layout, written + alt)
            if key in STORES:
                kind = 'store'
            elif key in ENVIRONMENTS:
                kind = 'environments'
            elif key in WORLDS:
                kind = 'world'
            elif key in TEMP_COPIES:
                kind = 'temp copies'
            elif key in OPAQUE:
                kind = 'opaque'
            elif children:
                kind = 'dir'
            else:
                raise ValueError(f'files.md, {SECTIONS[layout]}: {written + alt} lists nothing in it; name it in '
                                 'tools/files_doc.py (STORES, ENVIRONMENTS, TEMP_COPIES, WORLDS or OPAQUE)')
            out.append((path, kind))
        if children:
            stack.append((depth, '(?:' + '|'.join(folders) + ')' if len(folders) > 1 else folders[0] if folders else parent,
                          written + name))
    if layout == 'bukkit':
        for path in re.findall(r'`(dragonbackup/[^`]+)`', section(text, SECTIONS[layout])):
            out += parents('', path, 'in a world', names) + [(regex(path, names), 'in a world')]
    return [(r, k) for r, k in out if r]


def restores(game_folder_name: str, text: str = None) -> list:
    """Regexes of what restores keep in the game folder's RESTORES (the table), for this name."""
    text = DOC.read_text(encoding='utf-8') if text is None else text
    body = section(text, 'What restores keep, during and after')
    out = []
    for path in re.findall(r'^\| `([^`]+)` \|', body, re.M):
        parts = re.split(r'(<[^>]*>)', path)
        out.append(''.join(re.escape(game_folder_name) if p == '<game folder>' else '[^/]+' if p.startswith('<')
                           else re.escape(p) for p in parts))
    return out


def matches(path: str, layout: str, text: str = None, names: dict = None) -> bool:
    """Whether the page names path (relative to the layout's root; folders end in /), with
    the placeholders names gives standing for those names only (see regex)."""
    for pattern, kind in rules(layout, text, names):
        if re.fullmatch(pattern, path):
            return True
        if kind in ('store', 'environments', 'opaque', 'world', 'temp copies'):
            m = re.match(pattern, path)
            if not m or m.end() == len(path):
                continue
            rest = path[m.end():]
            if kind == 'opaque':
                return True
            if kind == 'temp copies':
                if matches(TEMP + rest, 'singleplayer', text, names):
                    return True
                continue
            if kind == 'world':
                if any(re.fullmatch(r, rest) for r, k in rules(layout, text, names) if k == 'in a world'):
                    return True
                continue
            if kind == 'environments':
                rest = rest.split('/', 1)[1] if '/' in rest else ''
                if not rest:
                    return True
            if matches(rest, 'store', text, names):
                return True
    return False


def _walk(root: Path, prefix: str = ''):
    for p in sorted(root.rglob('*')):
        yield prefix + p.relative_to(root).as_posix() + ('/' if p.is_dir() and not p.is_symlink() else '')


def undocumented(game_folder: Path, layout: str, worlds=(), backup_root: Path = None, mirror_root: Path = None,
                 allow=()) -> list:
    """Dragon Backup's paths in and beside game_folder that files.md does not name. layout:
    singleplayer, server or bukkit; worlds: the world folders; backup_root: the folder for
    this game folder when backupStore is outside it; mirror_root: the same for a mirror
    folder outside it; allow: paths (relative to the game folder, or to backup_root's) the
    test itself put there."""
    text = DOC.read_text(encoding='utf-8')
    found = []  # (layout, path relative to its root)
    settings = 'plugins/DragonBackup' if layout == 'bukkit' else 'config/dragonbackup'
    if (game_folder / settings).is_dir():
        found += [(layout, p) for p in _walk(game_folder / settings, settings + '/')]
    backups = game_folder / 'dragon_backups'
    if backups.is_dir():
        found += [(layout, p) for p in _walk(backups, 'dragon_backups/')]
    if backup_root is not None:
        found += [('outside', p) for p in _walk(backup_root)]
    if mirror_root is not None:
        found += [('mirror', p) for p in _walk(mirror_root)]
    for world in worlds:
        own = Path(world) / 'dragonbackup'
        rel = Path(world).relative_to(game_folder).as_posix()
        if own.is_dir():
            found += [(layout, p) for p in _walk(own, f'{rel}/dragonbackup/')]
    for p in game_folder.iterdir():
        if re.search(r'dragon.?backup', p.name, re.I) and p.name not in ('dragon_backups',):
            found.append((layout, p.name + ('/' if p.is_dir() else '')))
    names = {'world': [Path(w).name for w in worlds], 'game folder': [game_folder.name],
             'server folder': [game_folder.name]} if worlds else None
    out = [p for kind, p in found if p not in allow and not matches(p, kind, text, names)]
    patterns = restores(game_folder.name, text)
    kept = game_folder / RESTORES
    for p in sorted(kept.iterdir()) if kept.is_dir() else ():
        name = p.name + ('/' if p.is_dir() else '')
        if not any(re.fullmatch(pattern, name) for pattern in patterns):
            out.append(f'{RESTORES}/{name}')
    for p in game_folder.parent.iterdir():
        if p != game_folder and (p.name.startswith(('dragonbackup_', RESTORES)) or '__dragonbackup_' in p.name):
            out.append('../' + p.name + ('/' if p.is_dir() else ''))
    return out


def assert_documented(game_folder: Path, layout: str, **kwargs):
    missing = undocumented(game_folder, layout, **kwargs)
    assert not missing, ('docs/files.md does not name these files Dragon Backup left (add them, or tell '
                         'tools/files_doc.py what a folder holds):\n  ' + '\n  '.join(missing))
