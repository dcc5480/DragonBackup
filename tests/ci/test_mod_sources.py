"""Rules the mods' Java sources keep, checked on the sources themselves."""
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
# Forge 1.5.2 and 1.6.4 (forge-legacy) have no such check, and their client exit calls System.exit.
MOD_SOURCES = ['mod-common', 'fabric-mod', 'neoforge-mod', 'forge-modern', 'forge-1165', 'forge-1202', 'forge-12111',
               'forge-mod', 'forge-1122', 'forge-1102', 'bukkit-plugin']


def test_only_process_exit_ends_the_process():
    # Forge (seen on 1.12.2) warns in the game's log about every mod class it loads that calls
    # System.exit or Runtime.halt (docs/mod-architecture.md, "Ending the process"), so those
    # calls stay in ProcessExit, which the game loads only when one runs.
    call = re.compile(r'System\.exit\(|Runtime\.getRuntime\(\)\.halt\(')
    found = []
    for folder in MOD_SOURCES:
        for path in (ROOT / folder).glob('src/**/*.java'):
            if path.name == 'ProcessExit.java':
                continue
            for number, line in enumerate(path.read_text(encoding='utf-8').splitlines(), 1):
                if call.search(line.split('//')[0]):
                    found.append(f'{path.relative_to(ROOT)}:{number}')
    assert found == []
