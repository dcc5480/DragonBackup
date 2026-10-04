"""Test array diffing functionality."""
import sys
sys.path.insert(0, 'src')

from dragonbackup.chunk_diff import (
    compute_nbt_diff, apply_nbt_diff, serialize_diff, deserialize_diff,
    DiffOperation, ChunkDiff, _diff_array, _is_fixed_size_list
)
from dragonbackup.nbt import IntArray, LongArray


def test_sparse_array_diff():
    """Test array diffing with sparse changes."""
    print('=== Test 1: Sparse Array Diff ===')
    old_arr = IntArray([1, 2, 3, 4, 5, 6, 7, 8, 9, 10])
    new_arr = IntArray([1, 2, 99, 4, 5, 6, 7, 88, 9, 10])  # 2 changes = 20%
    result = _diff_array(old_arr, new_arr)
    print(f'Sparse diff (20% changed): {result}')
    assert result == [(2, 99), (7, 88)], f'Expected [(2, 99), (7, 88)], got {result}'
    print('PASS')


def test_dense_array_diff():
    """Test array diffing with dense changes (>50%)."""
    print('\n=== Test 2: Dense Array Diff ===')
    old_arr = IntArray([1, 2, 3, 4, 5, 6, 7, 8, 9, 10])
    new_arr = IntArray([11, 12, 13, 14, 15, 16, 7, 8, 9, 10])  # 6 changes = 60%
    result = _diff_array(old_arr, new_arr)
    print(f'Dense diff (60% changed): {result}')
    assert result is None, f'Expected None for dense diff, got {result}'
    print('PASS')


def test_fixed_size_list_detection():
    """Test fixed-size list detection (case insensitive)."""
    print('\n=== Test 3: Fixed-Size List Detection ===')
    assert _is_fixed_size_list("Entities[0].Pos", []) == 3
    assert _is_fixed_size_list("Level.Entities[0].Pos", []) == 3
    assert _is_fixed_size_list("Motion", []) == 3
    assert _is_fixed_size_list("entity.rotation", []) == 2
    assert _is_fixed_size_list("Other", []) is None
    print('PASS')


def test_nbt_diff_with_array():
    """Test full NBT diff with arrays."""
    print('\n=== Test 4: NBT Diff with Array ===')
    old_nbt = {
        'Level': {
            'Data': IntArray([1, 2, 3, 4, 5]),
            'Pos': [1.0, 2.0, 3.0],
            'Name': 'test'
        }
    }
    new_nbt = {
        'Level': {
            'Data': IntArray([1, 99, 3, 4, 5]),  # 1 change = 20%
            'Pos': [1.0, 5.0, 3.0],  # Y changed
            'Name': 'test'
        }
    }
    ops = compute_nbt_diff(old_nbt, new_nbt)
    print(f'Operations: {ops}')
    
    # Check we got ARRAY_PATCH for the IntArray
    array_ops = [o for o in ops if o[1] == DiffOperation.ARRAY_PATCH]
    assert len(array_ops) == 1, f'Expected 1 ARRAY_PATCH, got {len(array_ops)}'
    
    # Check we got SET for Pos element
    pos_ops = [o for o in ops if 'Pos' in o[0]]
    assert len(pos_ops) == 1, f'Expected 1 Pos operation, got {len(pos_ops)}'
    print('PASS')
    return ops


def test_serialization(ops):
    """Test serialize and deserialize."""
    print('\n=== Test 5: Serialization ===')
    diff = ChunkDiff(base_hash='abc123', operations=ops)
    serialized = serialize_diff(diff)
    print(f'Serialized size: {len(serialized)} bytes')
    restored = deserialize_diff(serialized)
    print(f'Restored ops count: {len(restored.operations)}')
    assert len(restored.operations) == len(ops)
    print('PASS')


def test_apply_diff():
    """Test applying diff."""
    print('\n=== Test 6: Apply Diff ===')
    old_nbt = {
        'Level': {
            'Data': IntArray([1, 2, 3, 4, 5]),
            'Pos': [1.0, 2.0, 3.0],
            'Name': 'test'
        }
    }
    new_nbt = {
        'Level': {
            'Data': IntArray([1, 99, 3, 4, 5]),
            'Pos': [1.0, 5.0, 3.0],
            'Name': 'test'
        }
    }
    ops = compute_nbt_diff(old_nbt, new_nbt)
    result = apply_nbt_diff(old_nbt, ops)
    
    print(f'Result Data: {list(result["Level"]["Data"].data)}')
    print(f'Result Pos: {result["Level"]["Pos"]}')
    
    assert list(result['Level']['Data'].data) == [1, 99, 3, 4, 5]
    assert result['Level']['Pos'] == [1.0, 5.0, 3.0]
    print('PASS')


if __name__ == '__main__':
    test_sparse_array_diff()
    test_dense_array_diff()
    test_fixed_size_list_detection()
    ops = test_nbt_diff_with_array()
    test_serialization(ops)
    test_apply_diff()
    print('\n=== All tests passed! ===')
