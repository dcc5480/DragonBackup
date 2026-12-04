"""The test harness's own housekeeping: a finished server's pipes closed (a day of games in one
session ran out of macOS's 256 open files), the CurseForge API retried through an outage, and
before macOS 11 a mod build's own Java release among the JDKs Gradle is given."""
import subprocess
import sys
import urllib.error

import modpack_series
from harness import fetch, server


def test_a_finished_servers_pipes_are_closed_and_it_is_no_longer_tracked():
    process = subprocess.Popen([sys.executable, '-c', 'print("Done (1.0s)!")'], stdin=subprocess.PIPE,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    server._live_servers.add(process)
    assert process.stdout.read().strip() == b'Done (1.0s)!'
    server._close_pipes(process)
    assert process.stdout.closed and process.stdin.closed
    assert process not in server._live_servers


def test_the_curseforge_api_is_asked_again_through_an_outage(monkeypatch):
    calls = []

    class Response:
        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

        def read(self, *a):
            return b'{"data": {"id": 1}}'

    def urlopen(request, timeout):
        calls.append(request.full_url)
        if len(calls) < 3:
            raise urllib.error.URLError(OSError(11001, 'getaddrinfo failed'))
        return Response()

    monkeypatch.setattr(modpack_series, 'api_key', lambda: 'key')
    monkeypatch.setattr(modpack_series.urllib.request, 'urlopen', urlopen)
    monkeypatch.setattr(modpack_series.time, 'sleep', lambda s: None)
    assert modpack_series.api('/mods/1') == {'id': 1}
    assert len(calls) == 3


def test_before_macos_11_a_build_gets_its_own_java_release(monkeypatch, tmp_path):
    monkeypatch.setattr(fetch, '_old_macos', lambda: True)
    monkeypatch.setattr(fetch, 'java_for', lambda major: tmp_path / f'jdk-{major}' / 'bin' / 'java')
    paths = lambda args: next(a for a in args if 'installations.paths=' in a).split('=', 1)[1].split(',')
    assert [p.rsplit('-', 1)[1] for p in paths(fetch.gradle_args())] == ['8', '17', '21', '25']
    assert [p.rsplit('-', 1)[1] for p in paths(fetch.gradle_args('16'))] == ['8', '16', '17', '21', '25']
    monkeypatch.setattr(fetch, '_old_macos', lambda: False)
    assert fetch.gradle_args('16') == [] and fetch.legacy_client_java() is None
