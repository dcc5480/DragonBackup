"""Folders and files whose names say they must never be sent to anyone (an account
switcher's saved logins, for one: `*DO_NOT_SEND*`, `*DO_NOT_SHARE*`, any case). Backups leave
them out by default, and the tools never list, read or copy what is inside them either."""
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

SENSITIVE = re.compile(r'do_not_(send|share)', re.IGNORECASE)


def is_sensitive(name: str) -> bool:
    return bool(SENSITIVE.search(name))


def files(root: Path):
    """Every file under root, without going into sensitive folders or listing sensitive files."""
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if not is_sensitive(d)]
        for name in filenames:
            if not is_sensitive(name):
                yield Path(dirpath) / name


def holds_sensitive(root: Path) -> bool:
    for dirpath, dirnames, filenames in os.walk(root):
        if any(is_sensitive(n) for n in dirnames + filenames):
            return True
    return False


def copy_tree(src: Path, dest: Path) -> None:
    """Copies a folder without its sensitive parts: an APFS clone on macOS when there are
    none, else a plain copy that skips them."""
    if sys.platform == 'darwin' and not holds_sensitive(src):
        subprocess.run(['cp', '-c', '-R', str(src), str(dest)], check=True)
    else:
        shutil.copytree(src, dest, symlinks=True, ignore=lambda _, names: [n for n in names if is_sensitive(n)])
