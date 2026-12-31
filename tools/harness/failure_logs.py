"""Keeps a failed game test's logs (DRAGONBACKUP_FAILURE_LOGS names the folder; the long run
sets it). Each failed test gets a folder holding the failure as pytest reports it, written at
once (a run stopped early still has it), and the harness's, the game's and the helpers' logs
from its temporary folder, which pytest would delete or a later session would replace."""
import os
import re
import shutil
from pathlib import Path

NAMES = re.compile(r'harness-.*\.(log|txt)|latest\.log|ForgeModLoader-.*\.log|.*restore-helper\.log|hs_err_pid.*\.log|'
                   r'crash-.*\.txt|jstack-.*\.txt')
MAX_BYTES = 20 * 1024 * 1024


def keep(item, report) -> None:
    folder = os.environ.get('DRAGONBACKUP_FAILURE_LOGS')
    tmp_path = getattr(item, 'funcargs', {}).get('tmp_path')
    if not folder:
        return
    out = Path(folder) / re.sub(r'[^\w.\[\]-]+', '_', item.nodeid)[-150:]
    out.mkdir(parents=True, exist_ok=True)
    with open(out / f'failure-{report.when}.txt', 'w', encoding='utf-8', errors='replace') as f:
        f.write(report.longreprtext)
    if tmp_path is not None and Path(tmp_path).is_dir():
        copy_logs(Path(tmp_path), out)


def copy_logs(source: Path, out: Path) -> None:
    """Copies the logs under source to the same places under out."""
    for path in source.rglob('*'):
        try:
            if NAMES.fullmatch(path.name) and path.is_file() and path.stat().st_size <= MAX_BYTES:
                target = out / path.relative_to(source)
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(path, target)
        except OSError:
            pass  # a file the game still holds, or gone meanwhile
