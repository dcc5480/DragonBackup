"""Test list matching and identity-based diffing functionality."""
import sys
sys.path.insert(0, 'src')

from dragonbackup.chunk_diff import (
    compute_nbt_diff, apply_nbt_diff, serialize_diff, deserialize_diff,
    DiffOperation, ChunkDiff, _get_item_identity, _diff_list_by_identity,
    _diff_list_set_fallback, _is_ordered_list_of_lists, _get_key_ci,
    _canonicalize_for_hash
)
from dragonbackup.nbt import IntArray, LongArray


def test_get_key_ci():
    """Test case-insensitive key lookup."""
    print('=== Test: Case-Insensitive Key Lookup ===')
    
    # Old format keys
    d1 = {'UUID': 'abc123', 'Slot': 5}
    assert _get_key_ci(d1, 'UUID') == 'abc123'
    assert _get_key_ci(d1, 'uuid') == 'abc123'
    assert _get_key_ci(d1, 'Slot') == 5
    assert _get_key_ci(d1, 'slot') == 5
    
    # New format keys
    d2 = {'uuid': 'def456', 'slot': 10}
    assert _get_key_ci(d2, 'UUID') == 'def456'
    assert _get_key_ci(d2, 'uuid') == 'def456'
    assert _get_key_ci(d2, 'Slot') == 10
    assert _get_key_ci(d2, 'slot') == 10
    
    print('PASS')


def test_get_item_identity():
    """Test identity extraction from list items."""
    print('\n=== Test: Item Identity Extraction ===')
    
    # UUID identity
    entity1 = {'UUID': 'abc-123-def', 'Pos': [1, 2, 3]}
    id1 = _get_item_identity(entity1)
    assert id1 == ('uuid', 'abc-123-def'), f'Expected uuid identity, got {id1}'
    
    # UUID as two longs
    entity2 = {'UUIDLeast': 12345, 'UUIDMost': 67890, 'Pos': [4, 5, 6]}
    id2 = _get_item_identity(entity2)
    assert id2 == ('uuid_pair', (12345, 67890)), f'Expected uuid_pair, got {id2}'
    
    # Slot identity
    item = {'Slot': 5, 'id': 'minecraft:diamond', 'Count': 64}
    id3 = _get_item_identity(item)
    assert id3 == ('slot', 5), f'Expected slot identity, got {id3}'
    
    # XYZ position identity
    tile_entity = {'x': 10, 'y': 64, 'z': -5, 'id': 'minecraft:chest'}
    id4 = _get_item_identity(tile_entity)
    assert id4 == ('xyz', (10, 64, -5)), f'Expected xyz identity, got {id4}'
    
    # No identity
    simple = {'Name': 'test', 'Value': 42}
    id5 = _get_item_identity(simple)
    assert id5 is None, f'Expected None for no identity, got {id5}'
    
    print('PASS')


def test_list_matching_by_uuid():
    """Test list diffing with UUID matching."""
    print('\n=== Test: List Matching by UUID ===')
    
    old_entities = [
        {'UUID': 'entity-1', 'Pos': [1, 2, 3], 'Health': 20},
        {'UUID': 'entity-2', 'Pos': [4, 5, 6], 'Health': 10},
        {'UUID': 'entity-3', 'Pos': [7, 8, 9], 'Health': 5},
    ]
    
    new_entities = [
        {'UUID': 'entity-1', 'Pos': [1, 2, 3], 'Health': 15},  # Health changed
        {'UUID': 'entity-3', 'Pos': [7, 8, 9], 'Health': 5},   # Unchanged
        {'UUID': 'entity-4', 'Pos': [10, 11, 12], 'Health': 20},  # Added
        # entity-2 removed
    ]
    
    ops = _diff_list_by_identity(old_entities, new_entities, 'strict', 'Entities')
    assert ops is not None, 'Identity matching should work'
    
    # Should have: DELETE entity-2, SET Health for entity-1, SET entity-4
    op_types = {op[1] for op in ops}
    assert DiffOperation.DELETE in op_types, 'Should have DELETE for entity-2'
    assert DiffOperation.SET in op_types, 'Should have SET operations'
    
    print(f'Operations: {len(ops)}')
    for op in ops:
        print(f'  {op[0]}: {op[1].value}')
    print('PASS')


def test_list_matching_by_slot():
    """Test list diffing with Slot matching."""
    print('\n=== Test: List Matching by Slot ===')
    
    old_inv = [
        {'Slot': 0, 'id': 'minecraft:diamond', 'Count': 64},
        {'Slot': 1, 'id': 'minecraft:iron_ingot', 'Count': 32},
        {'Slot': 5, 'id': 'minecraft:coal', 'Count': 16},
    ]
    
    new_inv = [
        {'Slot': 0, 'id': 'minecraft:diamond', 'Count': 60},  # Count changed
        {'Slot': 1, 'id': 'minecraft:iron_ingot', 'Count': 32},  # Unchanged
        {'Slot': 2, 'id': 'minecraft:gold_ingot', 'Count': 10},  # Added
        # Slot 5 removed
    ]
    
    ops = _diff_list_by_identity(old_inv, new_inv, 'strict', 'Items')
    assert ops is not None, 'Identity matching should work'
    
    print(f'Operations: {len(ops)}')
    for op in ops:
        print(f'  {op[0]}: {op[1].value}')
    print('PASS')


def test_list_matching_by_xyz():
    """Test list diffing with xyz position matching."""
    print('\n=== Test: List Matching by XYZ ===')
    
    old_tiles = [
        {'x': 10, 'y': 64, 'z': 5, 'id': 'minecraft:chest', 'Items': []},
        {'x': 20, 'y': 64, 'z': 10, 'id': 'minecraft:furnace', 'BurnTime': 0},
    ]
    
    new_tiles = [
        {'x': 10, 'y': 64, 'z': 5, 'id': 'minecraft:chest', 'Items': [{'Slot': 0}]},  # Items changed
        {'x': 30, 'y': 64, 'z': 15, 'id': 'minecraft:barrel', 'Items': []},  # Added
        # (20, 64, 10) removed
    ]
    
    ops = _diff_list_by_identity(old_tiles, new_tiles, 'strict', 'TileEntities')
    assert ops is not None, 'Identity matching should work'
    
    print(f'Operations: {len(ops)}')
    for op in ops:
        print(f'  {op[0]}: {op[1].value}')
    print('PASS')


def test_set_fallback():
    """Test set-based fallback for lists without identity."""
    print('\n=== Test: Set Fallback ===')
    
    old_list = [
        {'Name': 'attr1', 'Value': 10},
        {'Name': 'attr2', 'Value': 20},
    ]
    
    new_list = [
        {'Name': 'attr1', 'Value': 10},  # Unchanged
        {'Name': 'attr3', 'Value': 30},  # Added
        # attr2 removed
    ]
    
    ops = _diff_list_set_fallback(old_list, new_list, 'Attributes')
    
    print(f'Operations: {len(ops)}')
    for op in ops:
        print(f'  {op[0]}: {op[1].value}')
    
    # Should have REMOVE for attr2 and INSERT for attr3
    assert any(op[1] == DiffOperation.REMOVE for op in ops)
    assert any(op[1] == DiffOperation.INSERT for op in ops)
    print('PASS')


def test_ordered_list_of_lists():
    """Test PostProcessing-style ordered list of lists."""
    print('\n=== Test: Ordered List of Lists ===')
    
    assert _is_ordered_list_of_lists('Level.PostProcessing')
    assert _is_ordered_list_of_lists('post_processing')
    assert not _is_ordered_list_of_lists('Entities')
    
    old_nbt = {
        'PostProcessing': [
            [1, 2, 3],
            [4, 5, 6],
        ]
    }
    
    new_nbt = {
        'PostProcessing': [
            [1, 2, 99],  # Changed
            [4, 5, 6],   # Unchanged
        ]
    }
    
    ops = compute_nbt_diff(old_nbt, new_nbt)
    print(f'Operations: {ops}')
    
    # Should diff by index, not replace entire structure
    assert not any(op[0] == 'PostProcessing' and op[1] == DiffOperation.REPLACE for op in ops)
    print('PASS')


def test_full_diff_apply_cycle():
    """Test complete diff/apply cycle with mixed identity types."""
    print('\n=== Test: Full Diff/Apply Cycle ===')
    
    old_nbt = {
        'Level': {
            'Entities': [
                {'UUID': 'pig-1', 'Pos': [1.0, 64.0, 1.0], 'Health': 10},
                {'UUID': 'cow-1', 'Pos': [5.0, 64.0, 5.0], 'Health': 10},
            ],
            'TileEntities': [
                {'x': 10, 'y': 64, 'z': 10, 'id': 'minecraft:chest'},
            ],
        }
    }
    
    new_nbt = {
        'Level': {
            'Entities': [
                {'UUID': 'pig-1', 'Pos': [2.0, 64.0, 2.0], 'Health': 8},  # Moved and damaged
                {'UUID': 'sheep-1', 'Pos': [10.0, 64.0, 10.0], 'Health': 8},  # New
                # cow-1 removed
            ],
            'TileEntities': [
                {'x': 10, 'y': 64, 'z': 10, 'id': 'minecraft:chest'},  # Unchanged
                {'x': 20, 'y': 64, 'z': 20, 'id': 'minecraft:furnace'},  # New
            ],
        }
    }
    
    # Compute diff
    ops = compute_nbt_diff(old_nbt, new_nbt)
    print(f'Operations ({len(ops)}):')
    for op in ops:
        print(f'  {op[0]}: {op[1].value}')
    
    # Apply diff
    result = apply_nbt_diff(old_nbt, ops)
    
    # Verify result
    result_entities = result['Level']['Entities']
    assert len(result_entities) == 2, f'Expected 2 entities, got {len(result_entities)}'
    
    result_tiles = result['Level']['TileEntities']
    assert len(result_tiles) == 2, f'Expected 2 tile entities, got {len(result_tiles)}'
    
    # Verify pig position updated
    pig = next(e for e in result_entities if e.get('UUID') == 'pig-1')
    assert pig['Pos'][0] == 2.0, f'Pig X should be 2.0, got {pig["Pos"][0]}'
    
    print('PASS')


def test_serialization_with_identity():
    """Test serialization with identity-based operations."""
    print('\n=== Test: Serialization with Identity ===')
    
    old_nbt = {'Items': [{'Slot': 0, 'Count': 64}, {'Slot': 1, 'Count': 32}]}
    new_nbt = {'Items': [{'Slot': 0, 'Count': 60}, {'Slot': 2, 'Count': 16}]}
    
    ops = compute_nbt_diff(old_nbt, new_nbt)
    diff = ChunkDiff(base_hash='test123', operations=ops)
    
    serialized = serialize_diff(diff)
    print(f'Serialized size: {len(serialized)} bytes')
    
    restored = deserialize_diff(serialized)
    print(f'Restored ops: {len(restored.operations)}')
    
    # Apply restored diff
    result = apply_nbt_diff(old_nbt, restored.operations)
    assert len(result['Items']) == 2
    
    print('PASS')


if __name__ == '__main__':
    test_get_key_ci()
    test_get_item_identity()
    test_list_matching_by_uuid()
    test_list_matching_by_slot()
    test_list_matching_by_xyz()
    test_set_fallback()
    test_ordered_list_of_lists()
    test_full_diff_apply_cycle()
    test_serialization_with_identity()
    print('\n=== All list matching tests passed! ===')
