"""docs/chat-messages.md lists every message the mods show players. A text in the code that is
not on the page fails here, and so does a message on the page that the code no longer has.
Texts that never reach a player (the log's, rule files' comments, names of operations) are
listed below."""
import re
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
PAGE = REPO / 'docs' / 'chat-messages.md'
MODS = REPO / 'mod-common/src/main/java/io/github/dcc5480/dragonbackup'
ENGINE = REPO / 'core/src/main/java/io/github/dcc5480/dragonbackup/core'
# Only for the log or for files.
NOT_CHAT = {'DragonBackupConfig', 'LagMeter', 'TreeCopy', 'Log'}
# What an operation is called in the log, in "Failed to ..." or in the deletion queue, names
# of backups, threads, and texts only the log or a file has.
NOT_MESSAGES = {
    'Deferred restore swap failed', 'Left by an earlier restore', 'Replaced by a restore', 'Restore preparation failed',
    'Server thread', 'The backups were moved to', 'advance temp copy queue', 'broadcast backup start', 'broadcast backup success',
    'broadcast backup warning', 'broadcast cancel', 'broadcast restore phase update', 'broadcast restore preparation completion',
    'broadcast temp copy queue summary', 'finish the restore swap', 'list snapshots', 'prune orphaned artifacts',
    'put the chunks back', 'read the counts of snapshot', 'request restore shutdown', 'send a space warning', 'set note',
    'swap the restored world in', 'Manual backup', 'Repair after damage', 'Manual environment backup', 'Pre-restore both', 'Pre-restore chunks',
    'Pre-restore env', 'Pre-restore world', 'put back as it was before the restore', 'backups keep at least',
    'keep-free 0 restores anyway', 'backup data', 'yyyy-MM-dd HH:mm', 'it is empty', 'Warning: environment', 'Warning: world',
    'Error: the backup engine is unavailable', 'It is in this folder (rollback). Dragon Backup leaves this folder alone',
    'A restore failed while it swapped folders, and what it had moved aside could not be put back',
    'Cannot prune orphaned artifacts while a backup or restore operation is in progress',
    'Failed to resolve server instance', 'Failed to resolve live world root', 'Failed to parse temp copy queue summary',
    'The backup engine is unavailable', 'Timed out estimating filtered source size', 'Filtered size estimate failed with exit code',
    'notification file missing or unreadable', 'Interrupted while trying to', 'Unexpected end of region file',
    'the last run of the game had not ended half an hour after the restore was ready; nothing was changed',
    'the game or the computer stopped before the restore was put in place; nothing was changed',
    'the restore helper did not notice that the game had closed; nothing was changed',
}
# The engine's texts that reach chat: warnings in backups, refusals for space, the check before a chunk restore.
ENGINE_CHAT = {'snapshot/SnapshotCreator.java': r'(warn|alerts\.add)\(', 'util/SpaceGuard.java': r'return "Only .*backups keep',
               'edit/EditGuard.java': r'^return what', 'edit/UnfinishedEdit.java': r'^return "Finished',
               'util/DiskFull.java': r'return "The disk', 'snapshot/ChunkRestorer.java': r'(problems|notes)\.add\(|throw new (IllegalArgument|Refused)'}


FORMATS = r'%(?:\.\d+)?[a-z]|\n'  # String.format's, and the ends of lines


def tokens(source):
    """(kind, text) of Java source: 's' strings, 'w' words, 'p' other characters; comments left out."""
    out = []
    for m in re.finditer(r'//[^\n]*|/\*.*?\*/|"((?:[^"\\\n]|\\.)*)"|\'(?:[^\'\\\n]|\\.)+\'|([A-Za-z_]\w*)|(\S)', source, re.S):
        if m.group(1) is not None:
            text = re.sub(r'§.', '', m.group(1)).replace('[DragonBackup] ', '')
            out.append(('s', text.replace('\\n', '\n').replace('\\"', '"').replace('\\\\', '\\')))
        elif m.group(2):
            out.append(('w', m.group(2)))
        elif m.group(3):
            out.append(('p', m.group(3)))
    return out


def statements(source):
    current = []
    for token in tokens(source):
        if token[0] == 'p' and token[1] in ';{}':
            if current:
                yield current
            current = []
        else:
            current.append(token)


def joined(statement, constants):
    """The statement's texts, "a" + "b" as one and a named constant as its text."""
    out, plus = [], False
    for i, (kind, text) in enumerate(statement):
        if kind == 'w' and text in constants:
            kind, text = 's', constants[text]
        if kind == 's':
            if plus and out:
                out[-1] += text
            else:
                out.append(text)
            plus = i + 1 < len(statement) and statement[i + 1] == ('p', '+')
        elif not (kind == 'p' and text == '+'):
            plus = plus and (text == '.' or kind == 'w' and statement[i + 1:i + 2] == [('p', '.')])  # Class.CONSTANT
    return out


def read_constants(sources):
    constants = {}
    for _ in range(2):  # some name others
        for source in sources:
            for statement in statements(source):
                words = [t for k, t in statement]
                if 'final' in words and 'String' in words and '=' in words:
                    name = words[words.index('=') - 1]
                    texts = joined(statement[words.index('=') + 1:], {k: v for k, v in constants.items() if k != name})
                    if len(texts) == 1:
                        constants[name] = texts[0]
    return constants


def is_sentence(text):
    return bool(re.search(r'[A-Za-z]{2,}\S* [^ ]*[A-Za-z]', text))


def messages():
    """[(file, text)]: the texts in the code that reach a player."""
    files = [p for p in sorted(MODS.glob('*.java'))]
    sources = {p.stem: p.read_text(encoding='utf-8') for p in files}
    constants = read_constants(sources.values())
    out = []
    for name, source in sources.items():
        if name in NOT_CHAT:
            continue
        for statement in statements(source):
            if statement[:2] == [('w', 'Log'), ('p', '.')]:
                continue
            for text in joined(statement, constants):
                out += [(name, part.strip()) for part in re.split(FORMATS, text) if is_sentence(part)]
    for name, wanted in ENGINE_CHAT.items():
        for statement in statements((ENGINE / name).read_text(encoding='utf-8')):
            shown = ' '.join(f'"{t}"' if k == 's' else t for k, t in statement)
            if re.search(wanted, re.sub(r' ([.(]) ?', r'\1', shown)) or re.search(wanted, shown):
                out += [(name, part.strip()) for text in joined(statement, {}) for part in re.split(FORMATS, text) if is_sentence(part)]
    return [(name, text) for name, text in out if not any(text.strip(' .:;(-') .startswith(n) for n in NOT_MESSAGES)]


def page_text():
    return re.sub(r'\s+', ' ', PAGE.read_text(encoding='utf-8').replace('\\|', '|'))


def listed():
    """The messages of the page: the first column of its tables."""
    out = []
    for line in PAGE.read_text(encoding='utf-8').splitlines():
        cell = re.match(r'\| (`.+?`(?:, `.+?`)*) \|', line.replace('\\|', '\0'))
        if cell:
            out += [m.replace('\0', '|') for m in re.findall(r'`(.+?)`', cell.group(1))]
    return out


def made_of(part, everything, most=6):
    """Whether the text is in the code, whole or in a few pieces (the code picks between some)."""
    for _ in range(most):
        n = next((n for n in range(len(part), 0, -1) if part[:n] in everything), 0)
        part = part[n:]
        if not part or not n:
            break
    return not part


def test_every_message_in_the_code_is_on_the_page():
    found = messages()
    assert len(found) > 300, 'the texts in the code are no longer found'
    page = page_text()
    missing = sorted({f'{name}: {text}' for name, text in found if re.sub(r'\s+', ' ', text).strip(' .,:;(') not in page})
    assert not missing, ('add these to docs/chat-messages.md, with what causes them (or to NOT_MESSAGES here if no player '
                         'sees them):\n' + '\n'.join(missing))


def test_every_message_on_the_page_is_in_the_code():
    everything = '\0'.join(re.sub(r'\s+', ' ', text) for _, text in messages())
    everything += '\0'.join(re.sub(r'\s+', ' ', t) for f in ('cli/ModCommands.java', 'util/DiskFull.java')
                            for s in statements((ENGINE / f).read_text(encoding='utf-8')) for t in joined(s, {}))
    shown = listed()
    assert len(shown) > 200, 'the page lost its tables'
    gone = []
    for message in shown:
        for part in re.split(r'\{[^}]*\}', message):
            part = part.strip(' ✓.,:;()')
            if is_sentence(part) and not made_of(part, everything):
                gone.append(f'{part}   (in: {message})')
    assert not gone, 'docs/chat-messages.md has texts the code does not:\n' + '\n'.join(gone)


COLORS = {'a': 'green', 'e': 'yellow', 'c': 'red', '6': 'gold', '7': 'gray', 'f': 'white', '8': 'gray'}


def test_the_colors_are_the_codes():
    """Where a text in the code starts with a color, the page's rows starting with it name that color."""
    coded = {}
    for path in sorted(MODS.glob('*.java')):
        source = re.sub(r'"\s*\+\s*"', '', path.read_text(encoding='utf-8'))
        found = re.findall(r'"§([0-9a-f])(?:\[DragonBackup\] )?((?:[^"\\]|\\.)+)"', source)
        found += [('7', text) for text in re.findall(r'acknowledge\(source, "((?:[^"\\]|\\.)+)"', source)]
        for color, text in found:
            if is_sentence(text):
                coded.setdefault(re.split(FORMATS, text)[0].strip(), set()).add(COLORS[color])
    assert len(coded) > 100
    texts = {text for _, text in messages()} | set(coded)
    wrong, checked = [], 0
    for line in PAGE.read_text(encoding='utf-8').splitlines():
        row = re.match(r'\| `(.+?)` \| ([a-z][^|]*) \|', line.replace('\\|', '\0'))
        if not row:
            continue
        start = row.group(1).replace('\0', '|').split('{')[0].strip()
        text = max((t for t in texts if start.startswith(t)), key=len, default=None)  # the one it is, not one it starts like
        for color in coded.get(text, ()):
            checked += 1
            if color not in row.group(2):
                wrong.append(f'{start}: {row.group(2)} on the page, {color} in the code')
    assert checked > 100
    assert not wrong, '\n'.join(sorted(set(wrong)))


def test_no_message_is_red_by_accident():
    """A message without a color of its own is red, and kept as a problem, if it contains one of
    these words (BackupProcess.formatNotificationMessage): only one about a failure may."""
    source = (MODS / 'BackupProcess.java').read_text(encoding='utf-8')
    assert '"failed"' in source and '"aborted"' in source and '"error"' in source, 'the rule changed: change this test and the page'
    for line in PAGE.read_text(encoding='utf-8').splitlines():
        m = re.match(r'\| `(.+?)` \| (yellow|green) \|', line)
        if m and re.search('failed|aborted|error', re.sub(r'\{[^}]*\}', '', m.group(1)), re.I):
            text = m.group(1)
            assert re.search(r'No errors or warnings|had |scheduled|All-world backup finished|Mirror|Jars in', text), text
