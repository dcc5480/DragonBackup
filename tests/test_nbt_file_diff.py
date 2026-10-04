"""Tests for NBT file diffing functionality."""
import gzip
import sys
sys.path.insert(0, 'src')

from dragonbackup.chunk_diff import (
    compute_nbt_file_diff, apply_nbt_file_diff, is_nbt_file,
    serialize_diff, deserialize_diff
)
from dragonbackup.nbt import serialize_nbt, parse_nbt


def test_is_nbt_file():
    """Test NBT file extension detection."""
    assert is_nbt_file('level.dat') == True
    assert is_nbt_file('player.dat_old') == True
    assert is_nbt_file('test.nbt') == True
    assert is_nbt_file('test.txt') == False
    assert is_nbt_file('region.mca') == False
    assert is_nbt_file('data/villages.dat') == True
    print('is_nbt_file: OK')


def test_compute_nbt_file_diff():
    """Test computing diff between two NBT files."""
    old_nbt = {'Data': {'test': 1, 'value': 'hello'}}
    new_nbt = {'Data': {'test': 2, 'value': 'hello'}}
    old_data = gzip.compress(serialize_nbt('', old_nbt, compress=False))
    new_data = gzip.compress(serialize_nbt('', new_nbt, compress=False))
    
    diff = compute_nbt_file_diff(old_data, new_data, 'test:0')
    assert diff is not None
    assert len(diff.operations) > 0
    print(f'compute_nbt_file_diff: OK ({len(diff.operations)} operations)')


def test_serialize_deserialize():
    """Test diff serialization round-trip."""
    old_nbt = {'Data': {'test': 1}}
    new_nbt = {'Data': {'test': 2}}
    old_data = gzip.compress(serialize_nbt('', old_nbt, compress=False))
    new_data = gzip.compress(serialize_nbt('', new_nbt, compress=False))
    
    diff = compute_nbt_file_diff(old_data, new_data, 'test:0')
    diff_bytes = serialize_diff(diff)
    diff2 = deserialize_diff(diff_bytes)
    
    assert diff2.base_hash == diff.base_hash
    assert len(diff2.operations) == len(diff.operations)
    print('serialize/deserialize: OK')


def test_apply_nbt_file_diff():
    """Test applying diff to reconstruct file."""
    old_nbt = {'Data': {'test': 1, 'value': 'hello'}}
    new_nbt = {'Data': {'test': 2, 'value': 'hello'}}
    old_data = gzip.compress(serialize_nbt('', old_nbt, compress=False))
    new_data = gzip.compress(serialize_nbt('', new_nbt, compress=False))
    
    diff = compute_nbt_file_diff(old_data, new_data, 'test:0')
    result_data = apply_nbt_file_diff(old_data, diff)
    
    assert result_data is not None
    _, result_nbt = parse_nbt(result_data, compressed=True)
    assert result_nbt['Data']['test'] == 2
    assert result_nbt['Data']['value'] == 'hello'
    print('apply_nbt_file_diff: OK')


def test_empty_diff():
    """Test diff of identical files."""
    nbt = {'Data': {'test': 1}}
    data = gzip.compress(serialize_nbt('', nbt, compress=False))
    
    diff = compute_nbt_file_diff(data, data, 'test:0')
    assert diff is not None
    assert len(diff.operations) == 0
    print('empty diff: OK')


if __name__ == '__main__':
    test_is_nbt_file()
    test_compute_nbt_file_diff()
    test_serialize_deserialize()
    test_apply_nbt_file_diff()
    test_empty_diff()
    print('\nAll tests passed!')
