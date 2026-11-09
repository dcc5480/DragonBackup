"""The test harness's reading of the CI matrix, of the Minecraft ranges jars declare, and of the jars builds make."""
import os
import re

from harness.server import (ci_targets, fabric_runtime_versions, fabric_targets, forge_modern_runtime_versions,
                            in_range, neoforge_runtime_versions, project_jar, version_key)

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


def _in_maven_range(version, spec):
    """Whether version is in a Maven range of the form "[a]" or "[a,b]" (the only forms used)."""
    low, _, high = spec.strip('[]').partition(',')
    return version_key(low) <= version_key(version) <= version_key(high or low)


def test_forge_family_ranges():
    """Each Forge or NeoForge jar is tested at its range's ends, accepts the loader builds it is
    tested on, and no two jars of a loader claim the same Minecraft version."""
    for job, runtime in (('build-neoforge', neoforge_runtime_versions()),
                         ('build-forge-modern', forge_modern_runtime_versions())):
        targets = ci_targets(job)
        for version, (target, build) in runtime.items():
            entry = targets[target]
            spec = entry.get('minecraft_range', f'[{target}]')
            assert _in_maven_range(version, spec), (version, spec)
            loader_min = entry.get('loader_min', build)
            assert version_key(loader_min) <= version_key(build), (version, build, loader_min)
            claims = [t for t, e in targets.items() if _in_maven_range(version, e.get('minecraft_range', f'[{t}]'))]
            assert claims == [target], (version, claims)
        for target, entry in targets.items():
            ends = entry.get('minecraft_range', f'[{target}]').strip('[]').split(',')
            assert all(end in runtime for end in ends), (target, ends)


def test_the_jar_a_build_made_is_taken_whatever_else_is_beside_it(tmp_path):
    """Jars of older versions or names stay in build/libs, and may look newer (a copied folder)."""
    libs = tmp_path / 'build' / 'libs'
    libs.mkdir(parents=True)
    (tmp_path / 'gradle.properties').write_text('mod_version = 0.9.0\n')
    for name in ('dragonbackup-forge-152-0.9.0.jar', 'dragonbackup-forge-152-0.9.0-dev.jar',
                 'dragonbackup-forge-152-0.1.0.jar', 'dragonbackup-forge-152-0.10.0.jar', 'mcbackup-forge-152-0.9.0.jar'):
        (libs / name).write_bytes(b'')
    os.utime(libs / 'dragonbackup-forge-152-0.9.0.jar', (1, 1))
    assert project_jar(tmp_path, 'dragonbackup-forge-152').name == 'dragonbackup-forge-152-0.9.0.jar'

    (tmp_path / 'gradle.properties').unlink()
    (tmp_path / 'build.gradle').write_text("version = '0.10.0'\n")
    assert project_jar(tmp_path, 'dragonbackup-forge-152').name == 'dragonbackup-forge-152-0.10.0.jar'
