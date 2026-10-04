"""The test harness's reading of the CI matrix and of the Minecraft ranges jars declare."""
import re

from harness.server import ci_targets, fabric_runtime_versions, fabric_targets, in_range

from build_fabric_matrix import fabric_matrix


def test_in_range():
    assert in_range('1.21.5', '>=1.20.3 <=1.21.5')
    assert in_range('1.20.3', '>=1.20.3 <=1.21.5')
    assert not in_range('1.21.6', '>=1.20.3 <=1.21.5')
    assert in_range('1.21', '>=1.21 <1.21.2') and not in_range('1.21.2', '>=1.21 <1.21.2')
    assert in_range('26.1', '*')
    assert in_range('1.20.1', '1.20.1') and not in_range('1.20', '1.20.1')
    assert in_range('1.16', '>=1.16') and not in_range('1.15.2', '>=1.16')


def test_matrix_entries_are_complete():
    """Comment lines inside a matrix entry must not be read as keys or end the entry."""
    for job in ('build-fabric', 'build-forge-modern', 'build-neoforge'):
        for version, entry in ci_targets(job).items():
            assert entry['mc_version'] == version
            assert all(re.fullmatch(r'[a-z][a-z0-9_]*', key) for key in entry), entry
    assert {e['mc_version'] for e in fabric_matrix()} == set(fabric_targets())
    assert all('java_release' in e for e in fabric_matrix())


def test_every_tested_version_is_in_its_jars_range():
    for version, target in fabric_runtime_versions().items():
        entry = fabric_targets()[target]
        assert in_range(version, entry.get('minecraft_range', target)), (version, target)


def test_declared_ranges_do_not_overlap():
    """Two Fabric jars must never both claim a Minecraft version."""
    entries = list(fabric_targets().values())
    for version in fabric_runtime_versions():
        claims = [e['mc_version'] for e in entries if in_range(version, e.get('minecraft_range', e['mc_version']))]
        assert len(claims) == 1, (version, claims)
