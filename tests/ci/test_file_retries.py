"""Deletes and renames that other programs briefly get in the way of (Finder's .DS_Store
on macOS, open file handles on Windows)."""
import threading
import time

from dragonbackup.cli import _move_with_retries, _remove_path_with_retries


def test_delete_survives_files_appearing_while_deleting(tmp_path):
    root = tmp_path / 'world'
    for i in range(50):
        (root / f'region{i}').mkdir(parents=True)
        (root / f'region{i}' / 'r.0.0.mca').write_bytes(bytes(4096))
    stop = threading.Event()

    def intruder():
        end = time.monotonic() + 0.3
        while not stop.is_set() and time.monotonic() < end:
            for i in range(50):
                try:
                    (root / f'region{i}' / '.DS_Store').write_bytes(b'\1')
                except OSError:
                    pass

    thread = threading.Thread(target=intruder)
    thread.start()
    try:
        _remove_path_with_retries(root)
    finally:
        stop.set()
        thread.join()
    _remove_path_with_retries(root)  # the intruder may have recreated a folder at the end
    assert not root.exists()


def test_move_waits_for_a_file_held_open(tmp_path):
    source = tmp_path / 'live'
    source.mkdir()
    (source / 'level.dat').write_bytes(b'\1\2\3')
    opened = threading.Event()

    def holder():
        with open(source / 'level.dat', 'rb'):
            opened.set()
            time.sleep(0.4)

    thread = threading.Thread(target=holder)
    thread.start()
    opened.wait()
    _move_with_retries(source, tmp_path / 'rollback')
    thread.join()
    assert (tmp_path / 'rollback' / 'level.dat').read_bytes() == b'\1\2\3'
    assert not source.exists()
