"""Sample worlds of one machine, named in a file that is not in the repository.

The tools know the generated series (Sample Worlds/Generated, which tools/harness/generate_series.py
makes on any machine) by themselves. Worlds of your own (copies of worlds you played, game
folders) are named in Sample Worlds/samples.json, gitignored with the rest of Sample Worlds/, so
the file travels with the worlds when you copy the folder to another machine. Paths in it are relative to the repository's folder (or absolute):

    {
      "series": {
        "NAME": {"worlds": ["Sample Worlds/Tests/NAME/1", "Sample Worlds/Tests/NAME/2"],
                 "environment": "Sample Environments/GAME",   (optional: backed up with each snapshot)
                 "args": ["--mutate", "3"],                   (optional: more run_series.py options)
                 "long_run": "own",                           (optional: a step of tools/long_run.py in this group)
                 "bench": true}                               (optional: one of tools/bench.py's default series)
      },
      "worlds": {
        "large": [{"world": "...", "environment": "..."}],    (progress_check.py, windows_speed.py: the first one there)
        "medium-1.21.11": "Sample Worlds/Tests/..."           (a 1.21.11 world of about 90 MB: full_disk.py,
      },                                                       kill_loop.py, tools/long_run.py's upgrade-own-12111)
      "environment_series": {"store": "...", "snapshots": [43, 87]},
                                                              (tools/bench.py's env-series: an environment store's
                                                               snapshots 43 to 87, replayed in order)
      "corpus": {"1.21.11": ["Sample Worlds/Tests/...", ...]} (tools/build_test_corpus.py: throwaway worlds only)
    }

    python3 tools/run_series.py --preset NAME     # a series from the file
"""
from __future__ import annotations

import json
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
FILE = REPO / 'Sample Worlds' / 'samples.json'


def _path(text: str) -> Path:
    return REPO / text  # an absolute path stays as it is


def _load() -> dict:
    return json.loads(FILE.read_text(encoding='utf-8')) if FILE.exists() else {}


def series() -> dict:
    """NAME -> {'worlds': [Path], 'environment': Path or None, 'args': [str], 'long_run': group or None,
    'bench': bool}, as the file names them (empty without the file)."""
    found = {}
    for name, entry in _load().get('series', {}).items():
        found[name] = {'worlds': [_path(w) for w in entry['worlds']],
                       'environment': _path(entry['environment']) if entry.get('environment') else None,
                       'args': [str(a) for a in entry.get('args', [])], 'long_run': entry.get('long_run'),
                       'bench': bool(entry.get('bench'))}
    return found


def worlds(role: str) -> list:
    """[(world, environment or None)] the file names for a role, in its order."""
    entries = _load().get('worlds', {}).get(role, [])
    found = []
    for entry in entries if isinstance(entries, list) else [entries]:
        if isinstance(entry, str):
            entry = {'world': entry}
        found.append((_path(entry['world']), _path(entry['environment']) if entry.get('environment') else None))
    return found


def world(role: str):
    """The first (world, environment or None) of a role that is on this machine, else (None, None)."""
    return next(((w, e) for w, e in worlds(role) if w.is_dir()), (None, None))


def environment_series():
    """(store, [snapshot numbers]) for tools/bench.py's env-series, or None."""
    entry = _load().get('environment_series')
    if not entry:
        return None
    first, last = entry['snapshots']
    return _path(entry['store']), list(range(first, last + 1))


def corpus() -> dict:
    """LABEL -> [Path]: the worlds tools/build_test_corpus.py takes chunks from (empty without the file)."""
    return {label: [_path(w) for w in worlds] for label, worlds in _load().get('corpus', {}).items()}
