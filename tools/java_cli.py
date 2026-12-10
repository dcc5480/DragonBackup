"""Running Dragon Backup's command-line tool (the Java engine, core/) from the tests and tools.

Build it first: (cd core && ./gradlew cliJar). DRAGONBACKUP_CLI_JAR names another jar.
"""
import os
import shutil
import subprocess
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
CLI_JAR = Path(os.environ.get('DRAGONBACKUP_CLI_JAR') or REPO / 'core' / 'build' / 'libs' / 'dragonbackup-cli.jar')
_frozen_jar = None
_command = None


def java_env():
    env = dict(os.environ)
    if 'JAVA_HOME' not in env:
        jdk = Path.home() / '.cache/dragonbackup-harness/jdks/temurin-21-aarch64'
        homes = sorted(jdk.glob('*/Contents/Home'))
        if homes:
            env['JAVA_HOME'] = str(homes[0])
    return env


def java_executable():
    home = java_env().get('JAVA_HOME')
    if home:
        exe = Path(home) / 'bin' / ('java.exe' if os.name == 'nt' else 'java')
        if exe.exists():
            return str(exe)
    return 'java'


# JVM arguments every CLI run gets (the CI tests' conftest adds to them).
DEFAULT_JVM_ARGS = []


def java_command(extra_jvm_args=()):
    """[java, ..., -jar, jar] for the CLI. The jar is copied once per run, so rebuilding it
    (e.g. by a mod build) cannot change the engine under a running test."""
    global _frozen_jar, _command
    if _command is None:
        if _frozen_jar is None:
            if not CLI_JAR.exists():
                raise SystemExit('Build the Java CLI first: (cd core && ./gradlew cliJar)')
            _frozen_jar = Path(tempfile.mkdtemp(prefix='dragonbackup-cli-')) / 'dragonbackup-cli.jar'
            shutil.copy2(CLI_JAR, _frozen_jar)
        java = java_executable()
        flag = '--enable-native-access=ALL-UNNAMED'  # Java 17+; 24+ warns about sqlite-jdbc without it
        ok = subprocess.run([java, flag, '-version'], capture_output=True).returncode == 0
        _command = [java, *([flag] if ok else []), '-jar', str(_frozen_jar)]
    # DEFAULT_JVM_ARGS first: a later -D of the same property (extra_jvm_args) wins.
    extra = [*DEFAULT_JVM_ARGS, *extra_jvm_args]
    if extra:
        return [_command[0], *extra, *_command[1:]]
    return _command


def cli(*args, jvm_args=(), **kwargs):
    """Runs the CLI quietly (-q) and returns the finished process (stdout and stderr as text)."""
    return subprocess.run([*java_command(jvm_args), '-q', *map(str, args)], capture_output=True, text=True,
                          env=java_env(), **kwargs)


def run_with_engine(source, *args):
    """Runs a single-file Java program with the engine on its class path (same jar as cli)."""
    java_command()
    return subprocess.run([java_executable(), '-cp', str(_frozen_jar), str(source), *map(str, args)], capture_output=True,
                          text=True, env=java_env())
