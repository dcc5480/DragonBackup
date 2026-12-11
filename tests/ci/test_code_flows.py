"""docs/code-flows.md is drawn by hand: every class, method, field, thread, command and
option its diagrams name must be in the code, and every word in them that looks like a
command must be one or be listed here as a plain word. Every link in the docs must lead to
a file and, with a #, to a heading there."""
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / 'tools'))
import docs_coverage  # noqa: E402

PAGE = REPO / 'docs' / 'code-flows.md'
# Words with hyphens in the diagrams that are not engine commands.
PLAIN = {'save-off', 'save-on', 'pre-restore'}


def diagrams():
    return re.findall(r'```mermaid\n(.*?)```', PAGE.read_text(encoding='utf-8'), re.S)


def java_sources():
    globs = ('core/src/main/java/**/*.java', 'mod-common/src/main/java/**/*.java', '*-mod/src/main/java/**/*.java',
             'forge-*/src/main/java/**/*.java', 'bukkit*/src/main/java/**/*.java')
    return {p.stem: p.read_text(encoding='utf-8') for g in globs for p in REPO.glob(g)}


def names_in(text):
    """What a diagram names: threads, Class.member, classes, members, commands, options."""
    text = re.sub(r'\b(?:sequenceDiagram|flowchart|subgraph|participant)\b', ' ', text)  # Mermaid's own words
    threads = set(re.findall(r'\b(?:DragonBackup|dragonbackup)-[A-Za-z]+\b', text))
    rest = re.sub(r'\b(?:DragonBackup|dragonbackup)-[A-Za-z]+\b', ' ', text)
    qualified = set(re.findall(r'\b([A-Z][A-Za-z0-9]+)\.([a-z][A-Za-z0-9]*)\b', rest))
    rest = re.sub(r'\b[A-Z][A-Za-z0-9]+\.[a-z][A-Za-z0-9]*\b', ' ', rest)
    classes = set(re.findall(r'\b[A-Z][a-z0-9]+(?:[A-Z][a-z0-9]*)+\b', rest))
    members = set(re.findall(r'\b[a-z]+[A-Z][A-Za-z0-9]*\b', rest))
    options = set(re.findall(r'(?<![\w-])--[a-z][a-z0-9-]+', rest))
    rest = re.sub(r'(?<![\w-])--[a-z][a-z0-9-]+', ' ', rest)
    commands = set(re.findall(r'(?<![\w.#/-])[a-z]+(?:-[a-z]+)+(?![\w-])', rest))
    return threads, qualified, classes, members, options, commands


def test_every_name_in_the_diagrams_is_in_the_code():
    sources = java_sources()
    everything = '\n'.join(sources.values())
    inventory = docs_coverage.inventory()
    blocks = diagrams()
    assert len(blocks) >= 6, 'the page lost its diagrams'
    problems = []
    for block in blocks:
        threads, qualified, classes, members, options, commands = names_in(block)
        problems += [f'thread {t}' for t in sorted(threads) if f'"{t}"' not in everything]
        for cls, member in sorted(qualified):
            if cls not in sources:
                problems.append(f'class {cls} (in {cls}.{member})')
            elif not re.search(rf'\b{re.escape(member)}\b', sources[cls]):
                problems.append(f'{cls}.{member}')
        problems += [f'class {c}' for c in sorted(classes) if c not in sources]
        problems += [f'method or field {m}' for m in sorted(members) if not re.search(rf'\b{m}\b', everything)]
        problems += [f'option {o}' for o in sorted(options) if o not in inventory['cli option']]
        problems += [f'command {c}' for c in sorted(commands) if c not in inventory['cli command'] and c not in PLAIN]
    assert not problems, 'docs/code-flows.md names what the code does not have: ' + ', '.join(problems)


def test_names_are_found_by_kind():
    threads, qualified, classes, members, options, commands = names_in(
        'DragonBackup-AfterBackup runs BackupProcess.startBackup, then SourceScan and checkSpace;'
        ' mod-mirror --deep, save-off')
    assert threads == {'DragonBackup-AfterBackup'} and qualified == {('BackupProcess', 'startBackup')}
    assert classes == {'SourceScan'} and members == {'checkSpace'}
    assert options == {'--deep'} and commands == {'mod-mirror', 'save-off'}


def slug(heading):
    """GitHub's anchor for a heading."""
    return re.sub(r'[^\w\- ]', '', heading.replace('`', '').strip().lower()).replace(' ', '-')


def anchors(path):
    out, seen, fence = set(), {}, False
    for line in path.read_text(encoding='utf-8').splitlines():
        if line.startswith('```'):
            fence = not fence
        m = None if fence else re.match(r'#{1,6} (.*)', line)
        if m:
            s = slug(m.group(1))
            out.add(s if s not in seen else f'{s}-{seen[s]}')
            seen[s] = seen.get(s, 0) + 1
    return out


def test_every_link_in_the_docs_leads_somewhere():
    problems = []
    cache = {}
    for doc in [REPO / 'README.md', *sorted((REPO / 'docs').glob('*.md'))]:
        if doc.name in docs_coverage.LOCAL_DOCS:
            continue
        name = doc.relative_to(REPO).as_posix()
        for target in re.findall(r'\]\(([^)\s]+)\)', doc.read_text(encoding='utf-8')):
            if re.match(r'[a-z]+:', target):
                continue
            path, _, frag = target.partition('#')
            file = (doc.parent / path).resolve() if path else doc
            if not file.exists():
                problems.append(f'{name}: {target}: no such file')
            elif frag and file.suffix == '.md':
                if file not in cache:
                    cache[file] = anchors(file)
                if frag not in cache[file]:
                    problems.append(f'{name}: {target}: no such heading')
    assert not problems, '\n'.join(problems)


def test_each_diagram_names_existing_test_files():
    text = PAGE.read_text(encoding='utf-8')
    lines = re.findall(r'(?m)^Tests: (.*(?:\n(?!\n).*)*)', text)
    assert len(lines) >= 6, 'a diagram lost its tests'
    known = {Path(p).name for p in docs_coverage.inventory()['test file']}
    named = {n for line in lines for n in re.findall(r'`(test_\w+\.py)`', line)}
    assert named and not named - known, f'no such test files: {sorted(named - known)}'
