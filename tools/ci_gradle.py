#!/usr/bin/env python3
"""Runs ./gradlew in the current folder for CI, and again when a download failed.

The mod builds download from several servers (Forge's, NeoForge's, Fabric's, Mojang's), and
one that is down for a few minutes would fail every build that needs it. Only a build whose
output names a failed download is tried again; any other failure ends the job at once. The
new try asks the servers again (--refresh-dependencies), because Gradle remembers for a day
which files a server said it does not have.

    python3 ../tools/ci_gradle.py build -Pminecraft_version=1.21.1
"""
import re
import subprocess
import sys
import time

WAITS = (60, 180)  # seconds before the second and the third try

DOWNLOAD_FAILED = re.compile(
    r'Could not (resolve|GET|HEAD|download) '
    r'|Could not find (\S+:\S+|\S+\.(jar|pom|zip)\b|any (matching )?version)'
    r'|Failed to download|Received status code [45]\d\d'
    r'|HttpTimeoutException|SocketTimeoutException|UnknownHostException|SSLHandshakeException'
    r'|(Read|[Cc]onnect(ion)?) timed out|Connection (reset|refused)')


def _once(command):
    """Runs the command, passing its output on: its exit code, and the first line naming a
    failed download (None without one)."""
    failed = None
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as proc:
        for raw in proc.stdout:
            sys.stdout.buffer.write(raw)
            sys.stdout.buffer.flush()
            line = raw.decode('utf-8', 'replace')
            if failed is None and DOWNLOAD_FAILED.search(line):
                failed = line.strip()
    return proc.returncode, failed


def build(command, waits=WAITS, sleep=time.sleep):
    """The exit code of the last try."""
    code, failed = _once(command)
    for wait in waits:
        if code == 0 or failed is None:
            break
        print(f'\nci_gradle: a download failed ({failed}); trying again in {wait} s\n', flush=True)
        sleep(wait)
        code, failed = _once([*command, '--refresh-dependencies'])
    return code


if __name__ == '__main__':
    sys.exit(build(['./gradlew', *sys.argv[1:]]))
