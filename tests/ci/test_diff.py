"""Diffs must reproduce the new version exactly (verify-on-write must never be needed)."""
import itertools

import pytest
from conftest import corpus_chunks, corpus_files, corpus_pairs, corpus_versions, ids, CORPUS

from mcbackup.chunk_diff import (
    DIFF_VERIFY_STATS, ChunkDiff, apply_chunk_diff, apply_nbt_diff, apply_nbt_file_diff,
    compute_chunk_diff, compute_nbt_diff, compute_nbt_file_diff, deserialize_diff,
    reset_diff_verify_stats, serialize_diff,
)
from mcbackup.nbt import (
    Byte, EmptyList, Float, Int, Long, RawString, TagType, compress_nbt_container,
    parse_nbt, serialize_nbt,
)


def roundtrip_apply(old, new):
    """Diff old->new, send it through serialization, apply it, and return the result."""
    diff = ChunkDiff(base_hash='t:0', operations=compute_nbt_diff(old, new))
    restored = deserialize_diff(serialize_diff(diff))
    base = parse_nbt(serialize_nbt('', old, compress=False), compressed=False)[1]
    return serialize_nbt('', apply_nbt_diff(base, restored.operations), compress=False)


def expect_exact(old, new):
    assert roundtrip_apply(old, new) == serialize_nbt('', new, compress=False)


@pytest.mark.parametrize('pair', corpus_pairs(), ids=ids(corpus_pairs()))
def test_real_chunk_pairs_diff_exactly(pair):
    a, b = (p.read_bytes() for p in pair)
    diff = compute_chunk_diff(a, b, 'region:0,0:0')
    assert diff is not None, f'diff rejected by verify-on-write: {DIFF_VERIFY_STATS}'
    assert apply_chunk_diff(a, deserialize_diff(diff.serialized)) == b  # compressed bytes too


@pytest.mark.parametrize('version', corpus_versions())
def test_cross_chunk_diffs_verify(version):
    """Diffing unrelated chunks exercises every operation type."""
    chunks = sorted((CORPUS / version / 'chunks').glob('*.bin'))
    reset_diff_verify_stats()
    for a, b in itertools.pairwise(chunks):
        blob_a, blob_b = a.read_bytes(), b.read_bytes()
        if blob_a[4] == blob_b[4]:
            compute_chunk_diff(blob_a, blob_b, 'x:0')
    assert DIFF_VERIFY_STATS['mismatch'] == 0 and DIFF_VERIFY_STATS['error'] == 0, DIFF_VERIFY_STATS


def test_type_change_with_equal_value():
    expect_exact({'a': Int(5)}, {'a': Byte(5)})
    expect_exact({'l': [Int(1), Int(2)]}, {'l': [Byte(1), Byte(2)]})


def test_same_type_value_change_keeps_type():
    expect_exact({'t': Long(10), 'f': Float(1.5)}, {'t': Long(1 << 40), 'f': Float(2.25)})


def test_negative_zero_and_float_bits():
    expect_exact({'x': 0.0, 'r': [Float(0.0)]}, {'x': -0.0, 'r': [Float(-0.0)]})


def test_key_order_changes():
    expect_exact({'a': Int(1), 'b': Int(2), 'c': Int(3)}, {'c': Int(3), 'a': Int(1), 'b': Int(2)})
    expect_exact({'a': Int(1), 'b': Int(2)}, {'n': Int(0), 'a': Int(1), 'b': Int(2)})
    expect_exact({'outer': {'a': Int(1), 'b': Int(2)}}, {'outer': {'b': Int(2), 'a': Int(1)}})


def test_empty_list_element_type_change():
    expect_exact({'l': EmptyList(TagType.COMPOUND)}, {'l': []})
    expect_exact({'l': []}, {'l': EmptyList(TagType.INT)})


def test_underscore_keys_are_real_data():
    expect_exact({'_modData': Int(1)}, {'_modData': Int(2)})


def test_raw_strings_survive_diffs():
    expect_exact({'s': 'x'}, {'s': RawString(b'\xff\x00')})


@pytest.mark.parametrize('container', ['gzip:0', 'gzip:255', 'gziph:1f8b0800d2e0f96a02ff', 'zlib', 'raw'])
def test_nbt_file_containers_are_exact(container):
    old = compress_nbt_container(serialize_nbt('Data', {'v': Int(1)}, compress=False), container)
    new = compress_nbt_container(serialize_nbt('Data', {'v': Int(2), 'w': Byte(1)}, compress=False), container)
    diff = compute_nbt_file_diff(old, new, 'f:0')
    assert diff is not None
    assert apply_nbt_file_diff(old, deserialize_diff(diff.serialized)) == new


def test_nbt_file_root_name_change():
    old = compress_nbt_container(serialize_nbt('', {'v': Int(1)}, compress=False), 'gzip:0')
    new = compress_nbt_container(serialize_nbt('Named', {'v': Int(1)}, compress=False), 'gzip:0')
    diff = compute_nbt_file_diff(old, new, 'f:0')
    assert apply_nbt_file_diff(old, deserialize_diff(diff.serialized)) == new


def test_real_level_dat_versions_diff_exactly():
    for version in corpus_versions():
        files = sorted((CORPUS / version / 'files').glob('*_level.dat'))
        for a, b in itertools.pairwise(files):
            diff = compute_nbt_file_diff(a.read_bytes(), b.read_bytes(), 'level.dat:0')
            assert diff is not None
            assert apply_nbt_file_diff(a.read_bytes(), diff) == b.read_bytes()


def test_python_written_gzip_files_rebuild_exactly():
    import gzip
    old = gzip.compress(serialize_nbt('', {'v': Int(1)}, compress=False), mtime=1700000000)
    new = gzip.compress(serialize_nbt('', {'v': Int(2)}, compress=False), mtime=1700000123)
    diff = compute_nbt_file_diff(old, new, 'f:0')
    assert diff is not None
    assert apply_nbt_file_diff(old, deserialize_diff(diff.serialized)) == new
