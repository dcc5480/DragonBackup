"""Making files in a cloud-synced folder online-only (their data in the cloud only), as far as
the folder's sync tool lets it, and telling which files are: for tools/cloud_folders.py and
the client tests with the game folder in a synced one."""
import os
import subprocess
import sys
import time
from pathlib import Path

SF_DATALESS = 0x40000000  # macOS: the file's data is in the cloud only
WINDOWS_ONLINE_ONLY = 0x00400000 | 0x00001000  # FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS, _OFFLINE
EVICT_SWIFT = '''
import Foundation
var failed = false
for path in CommandLine.arguments.dropFirst() {
    do { try FileManager.default.evictUbiquitousItem(at: URL(fileURLWithPath: path)) }
    catch { print("\\(path)\\t\\(error.localizedDescription)"); failed = true }
}
exit(failed ? 1 : 0)
'''


SYSTEM_NAMES = ('.DS_Store', 'Thumbs.db', 'desktop.ini', 'Icon\r')  # which sync tools may never upload


def files_in(folder: Path) -> list:
    """The files in folder that backups keep (not the folder views Finder or Explorer add)."""
    return sorted(p for p in folder.rglob('*') if p.is_file() and not p.is_symlink()
                  and p.name not in SYSTEM_NAMES and not p.name.startswith('._'))


def online_only(path: Path) -> bool:
    st = os.stat(path)
    if os.name == 'nt':
        return bool(st.st_file_attributes & WINDOWS_ONLINE_ONLY)
    return bool(getattr(st, 'st_flags', 0) & SF_DATALESS)


class Evictor:
    """Makes files online-only, as far as the folder's sync tool lets it."""

    def __init__(self, work: Path):
        self.helper = None
        if sys.platform == 'darwin':
            source = work / 'evict.swift'
            source.write_text(EVICT_SWIFT)
            self.helper = work / 'evict'
            subprocess.run(['swiftc', '-O', '-o', str(self.helper), str(source)], check=True,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def request(self, paths: list) -> bool:
        """Asks for paths to be made online-only; False if the sync tool cannot do that at all."""
        if not paths:
            return True
        if os.name == 'nt':
            for p in paths:
                subprocess.run(['attrib', '+U', '-P', str(p)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            # FILE_ATTRIBUTE_UNPINNED sticks only on a cloud file (OneDrive's), not on others.
            return any(os.stat(p).st_file_attributes & 0x00100000 for p in paths)
        proc = subprocess.run([str(self.helper), *map(str, paths)], capture_output=True, text=True)
        return 'not supported' not in proc.stdout

    def evict(self, folder: Path, wait: float) -> tuple:
        """Every file in folder (but empty ones) online-only, retried while the sync tool has
        not uploaded them (it refuses until then), up to wait seconds. Returns (online-only,
        files, note)."""
        files = [p for p in files_in(folder) if p.stat().st_size > 0]
        deadline = time.monotonic() + wait
        refused_since = None
        while True:
            left = [p for p in files if not online_only(p)]
            if not left:
                return len(files), len(files), ''
            if not self.request(left):
                # Files just written may not be the sync tool's yet (OneDrive on Windows): it
                # cannot if they are still not after a minute.
                refused_since = refused_since or time.monotonic()
                if os.name != 'nt' or time.monotonic() - refused_since > 60:
                    return 0, len(files), 'the sync tool cannot make files online-only'
            else:
                refused_since = None
            # Windows dehydrates in the background; macOS refuses until uploaded.
            time.sleep(2)
            left = [p for p in files if not online_only(p)]
            if not left:
                return len(files), len(files), ''
            if time.monotonic() > deadline:
                return len(files) - len(left), len(files), f'{len(left)} file(s) not uploaded after {wait:.0f} s'
            time.sleep(5)
