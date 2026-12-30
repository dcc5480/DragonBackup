"""tools/ci_gradle.py: a CI build is tried again when a download failed, and only then."""
import sys

import pytest

from ci_gradle import DOWNLOAD_FAILED, build

# A stand-in for Gradle: try n prints the n-th message and fails, or succeeds without one.
FAKE = '''
import pathlib, sys
log = pathlib.Path(sys.argv[1])
tries = log.read_text().splitlines() if log.exists() else []
log.write_text('\\n'.join([*tries, ' '.join(sys.argv[3:]) or '-']))
messages = sys.argv[2].split('|')
if len(tries) < len(messages):
    print(messages[len(tries)], file=sys.stderr)
    sys.exit(1)
'''


@pytest.mark.parametrize('messages, code, tries, waited', [
    ('Read timed out', 0, 2, [1]),
    ('Read timed out|Could not find a:b:1.', 0, 3, [1, 2]),
    ('Read timed out|Read timed out|Read timed out', 1, 3, [1, 2]),
    ('A.java:3: error: cannot find symbol', 1, 1, []),
    ('Read timed out|A.java:3: error: cannot find symbol', 1, 2, [1]),
])
def test_tries(tmp_path, messages, code, tries, waited):
    (tmp_path / 'fake.py').write_text(FAKE)
    log, waits = tmp_path / 'log', []
    command = [sys.executable, str(tmp_path / 'fake.py'), str(log), messages]
    assert build(command, waits=(1, 2), sleep=waits.append) == code
    assert waits == waited
    assert log.read_text().splitlines() == ['-', *['--refresh-dependencies'] * (tries - 1)]


@pytest.mark.parametrize('line', [
    '   > Could not find guava-33.4.0-jre.jar (com.google.guava:guava:33.4.0-jre).',
    '   > Could not find net.minecraftforge:JarJarMetadata:0.3.19.',
    '      > Could not find any version that matches net.jodah:typetools:0.8.+.',
    "> Could not resolve all artifacts for configuration 'classpath'.",
    "            > Could not GET 'https://maven.example/a.pom'.",
    '   > Failed to download default tool: minecraft-mavenizer-0.5.21.jar',
    'Exception in thread "main" java.net.http.HttpTimeoutException: request timed out',
])
def test_failed_downloads(line):
    assert DOWNLOAD_FAILED.search(line)


@pytest.mark.parametrize('line', [
    "> Could not find method implementation() for arguments [a] on root project 'x'.",
    'A.java:3: error: cannot find symbol',
    "Execution failed for task ':compileJava'.",
    '> There were failing tests. See the report at: file:///build/reports/tests/test/index.html',
])
def test_other_failures(line):
    assert not DOWNLOAD_FAILED.search(line)
