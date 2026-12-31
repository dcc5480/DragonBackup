"""tools/ci_areas.py: which CI job groups a set of changed files runs."""
import pytest

from ci_areas import AREAS, areas


def _run(*paths):
    return {name for name, needed in areas(paths).items() if needed}


@pytest.mark.parametrize('paths, expected', [
    (['docs/install.md', 'README.md', 'LICENSE', 'THIRD-PARTY-NOTICES.txt'], set()),
    (['tests/server/test_fabric_server.py', 'tests/singleplayer/x.py'], set()),
    (['tools/mcdata/nbt.py'], {'engine'}),
    (['tests/ci/test_end_to_end.py', 'tools/harness/server.py'], {'engine'}),
    (['fabric-mod/src/main/java/A.java'], {'fabric'}),
    (['forge-1202/build.gradle', 'neoforge-mod/gradle.properties'], {'forge', 'neoforge'}),
    (['bukkit-plugin/build.gradle'], {'bukkit'}),
    (['mod-common/src/A.java'], {'bukkit', 'fabric', 'neoforge', 'forge'}),
    (['core/src/main/java/A.java'], set(AREAS)),
    (['.github/workflows/build.yml'], set(AREAS)),
    (['.github/dependabot.yml'], set()),
    (['.github/ISSUE_TEMPLATE/bug_report.yml', '.github/pull_request_template.md'], set()),
    (['tools/ci_areas.py'], set(AREAS)),
    (['somewhere-new/file.txt'], set(AREAS)),
])
def test_areas(paths, expected):
    assert _run(*paths) == expected
