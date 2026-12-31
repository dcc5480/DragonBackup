"""Every command, option, setting, property, environment variable, tool, test file, autopilot
op and main Java class is named in some doc (tools/docs_coverage.py). A docs-only push starts
no CI run, so a gap a docs change makes shows at the next push that changes code."""
import re

import docs_coverage


def test_everything_the_code_offers_has_a_home_in_the_docs():
    gaps = docs_coverage.missing()
    assert not gaps, 'name these in a doc (python3 tools/docs_coverage.py --missing):\n' + \
        '\n'.join(f'  {kind}: {item}' for kind, item in gaps)


def test_the_inventory_finds_each_kind():
    # A moved file or a changed code style would empty a kind and pass the test above vacuously.
    empty = [kind for kind, items in docs_coverage.inventory().items() if not items]
    assert not empty, f'the inventory found nothing for: {", ".join(empty)}'


def test_a_missing_name_is_reported(monkeypatch):
    real = docs_coverage.inventory()
    monkeypatch.setattr(docs_coverage, 'inventory', lambda: {**real, 'setting': ['noSuchSettingAnywhere']})
    assert ('setting', 'noSuchSettingAnywhere') in docs_coverage.missing()


def test_people_read_game_folder_not_environment():
    # The code still calls the game folder the environment; what it shows people must not.
    found = []
    sources = [p for p in docs_coverage.REPO.glob('*/src/**/*.java') if '/test/' not in p.as_posix() and 'test-mods' not in p.parts]
    assert len(sources) > 100
    for path in sources:
        for literal in re.findall(r'"((?:[^"\\\n]|\\.)*)"', path.read_text(encoding='utf-8')):
            text = literal.replace('\\n', '\n').replace('environment variable', '')
            if re.search(r'\bEnvironment\b|(?:^|\s)environment(?=[\s.,:;#]|$)', text) and re.search(r'[\s#]', text):
                found.append(f'{path.name}: {literal}')
    assert not found, 'say "game folder":\n' + '\n'.join(found)
