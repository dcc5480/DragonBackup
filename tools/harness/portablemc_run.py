"""Runs portablemc with fixes the test harness needs (python portablemc_run.py <portablemc args>).

- NeoForge 26.x installers use a {ROOT} variable (the installation folder, which holds
  libraries/) that portablemc 4.4.1 does not define.
- Versions without modern arguments get the game jar first on the class path. Forge 1.5.2
  and older replace the game's classes with their own copies (Forge 1.6 on patches them as
  they load), so with the game jar first the game starts without Forge; Mojang's launcher
  puts it last.
- Forge 49.0.x (1.20.3) finds its patched game jar under -DlibraryDirectory, or else under
  libraries/ in the game folder, as Mojang's launcher lays it out; portablemc keeps the game
  folder apart, so without the property the game exits silently at startup.
"""
import os
import re
import sys

import portablemc.forge as forge
import portablemc.standard as standard
from portablemc.cli import main

_finalize = forge.ForgeVersion._finalize_forge_internal


def _finalize_with_root(self, watcher):
    info = self._forge_post_info
    if info is not None:
        info.variables.setdefault('ROOT', str(self.context.libraries_dir.parent.absolute()))
    return _finalize(self, watcher)


forge.ForgeVersion._finalize_forge_internal = _finalize_with_root

_resolve_env = standard.Version._resolve_env


def _resolve_env_fixed(self, watcher):
    env = _resolve_env(self, watcher)
    jar = str(self._jar_path.absolute())
    paths = env.args_replacements['classpath'].split(os.pathsep)
    old_forge = re.match(r'forge-1\.([0-5])\b', self._hierarchy[0].id)
    if old_forge and paths[0] == jar:
        env.args_replacements['classpath'] = os.pathsep.join(paths[1:] + [jar])
    if env.main_class == 'net.minecraftforge.bootstrap.ForgeBootstrap' \
            and not any(a.startswith('-DlibraryDirectory=') for a in env.jvm_args):
        env.jvm_args.append(f'-DlibraryDirectory={self.context.libraries_dir.absolute()}')
    return env


standard.Version._resolve_env = _resolve_env_fixed

if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
