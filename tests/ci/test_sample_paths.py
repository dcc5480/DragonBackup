"""The tools and tests name no sample world of one machine: worlds of the maintainer's own (copies
of played worlds, game folders) are named in Sample Worlds/samples.json
(tools/samples.py). The generated series, which any machine can make, may be named."""
import re
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
# A path into Sample Worlds/Tests or Sample Environments, written either way.
OWN = re.compile(r"""'Sample Worlds'\s*/\s*'Tests'|Sample Worlds/Tests/[^.'"\s]|Sample Environments""")
# ingest_series.py's default work folder (Sample Worlds/Tests/<the --name given>); samples.py
# shows the file's form.
ALLOWED = {'tools/ingest_series.py', 'tools/samples.py'}


def test_tools_and_tests_name_no_world_of_one_machine():
    found = []
    for folder in ('tools', 'tests'):
        for path in sorted((REPO / folder).rglob('*.py')):
            rel = path.relative_to(REPO).as_posix()
            if rel in ALLOWED or rel == 'tests/ci/test_sample_paths.py':
                continue
            for n, line in enumerate(path.read_text(encoding='utf-8').splitlines(), 1):
                if OWN.search(line):
                    found.append(f'{rel}:{n}: {line.strip()}')
    assert not found, 'name these in Sample Worlds/samples.json (tools/samples.py):\n' + '\n'.join(found)
