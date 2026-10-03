"""Runs portablemc with fixes the test harness needs (python portablemc_run.py <portablemc args>).

- NeoForge 26.x installers use a {ROOT} variable (the installation folder, which holds
  libraries/) that portablemc 4.4.1 does not define.
"""
import sys

import portablemc.forge as forge
from portablemc.cli import main

_finalize = forge.ForgeVersion._finalize_forge_internal


def _finalize_with_root(self, watcher):
    info = self._forge_post_info
    if info is not None:
        info.variables.setdefault('ROOT', str(self.context.libraries_dir.parent.absolute()))
    return _finalize(self, watcher)


forge.ForgeVersion._finalize_forge_internal = _finalize_with_root

if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
