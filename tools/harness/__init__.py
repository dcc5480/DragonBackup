"""Headless Minecraft server harness for automated end-to-end tests of the mods.

fetch.py downloads (and caches) server jars, loaders, Fabric API and JDKs;
server.py runs a server with the mod installed and drives it over RCON.
"""

import signal as _signal
import threading as _threading


def _interrupt(signum, frame):
    raise KeyboardInterrupt(f'signal {signum}')


# Stopped by SIGTERM (timeout, long_run's stop), Python skips atexit and the tests' cleanup,
# leaving their games running with nobody reading their output: once the pipe fills, the
# game's logging blocks and the game with it. As an interrupt, the tests close them.
if (_threading.current_thread() is _threading.main_thread() and hasattr(_signal, 'SIGTERM')
        and _signal.getsignal(_signal.SIGTERM) == _signal.SIG_DFL):
    _signal.signal(_signal.SIGTERM, _interrupt)
