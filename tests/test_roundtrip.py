"""
Phase 0: Reversibility validation tests.

These tests verify that we can:
1. Parse NBT data correctly
2. Serialize NBT data back to bytes
3. Round-trip chunks through decompress -> parse -> serialize -> recompress
"""

import sys
from pathlib import Path

# Add src to path for imports
sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from mcbackup.nbt import (
    parse_nbt, serialize_nbt, serialize_nbt_canonical,
    nbt_equals, ByteArray, IntArray, LongArray,
    NBTReader, NBTWriter, TagType
)
from mcbackup.region import RegionFile, CompressionType
from mcbackup.canonical import (
    decode_chunk_blocks, get_chunk_block_palette,
    canonicalize_chunk, CanonicalConfig
)

import io


def test_nbt_primitives():
    """Test NBT primitive type round-trip."""
    print("Testing NBT primitives...")
    
    test_data = {
        'byte_val': 42,
        'short_val': 1000,
        'int_val': 100000,
        'long_val': 10000000000,
        'float_val': 3.14,
        'double_val': 2.71828,
        'string_val': 'Hello, Minecraft!',
    }
    
    # Serialize
    serialized = serialize_nbt('test', test_data, compress=False)
    
    # Parse back
    name, parsed = parse_nbt(serialized, compressed=False)
    
    assert name == 'test', f"Name mismatch: {name}"
    assert parsed['string_val'] == test_data['string_val']
    print("  Primitives OK")


def test_nbt_arrays():
    """Test NBT array type round-trip."""
    print("Testing NBT arrays...")
    
    test_data = {
        'byte_array': ByteArray(b'\x01\x02\x03\x04'),
        'int_array': IntArray([1, 2, 3, 4, 5]),
        'long_array': LongArray([100, 200, 300]),
        'list': [1, 2, 3],
    }
    
    serialized = serialize_nbt('test', test_data, compress=False)
    name, parsed = parse_nbt(serialized, compressed=False)
    
    assert parsed['byte_array'] == test_data['byte_array']
    assert parsed['int_array'] == test_data['int_array']
    assert parsed['long_array'] == test_data['long_array']
    assert parsed['list'] == test_data['list']
    print("  Arrays OK")


def test_nbt_nested():
    """Test NBT nested compound round-trip."""
    print("Testing NBT nested compounds...")
    
    test_data = {
        'outer': {
            'inner': {
                'value': 123
            },
            'list_of_compounds': [
                {'a': 1},
                {'b': 2},
            ]
        }
    }
    
    serialized = serialize_nbt('test', test_data, compress=False)
    name, parsed = parse_nbt(serialized, compressed=False)
    
    assert parsed['outer']['inner']['value'] == 123
    assert len(parsed['outer']['list_of_compounds']) == 2
    print("  Nested compounds OK")


def test_nbt_compression():
    """Test NBT compression round-trip."""
    print("Testing NBT compression...")
    
    test_data = {'value': 'test data for compression'}
    
    # Test gzip
    gzip_data = serialize_nbt('test', test_data, compress=True, compression_type='gzip')
    name, parsed = parse_nbt(gzip_data, compressed=True)
    assert parsed['value'] == test_data['value']
    print("  Gzip OK")
    
    # Test zlib
    zlib_data = serialize_nbt('test', test_data, compress=True, compression_type='zlib')
    name, parsed = parse_nbt(zlib_data, compressed=True)
    assert parsed['value'] == test_data['value']
    print("  Zlib OK")


def test_canonical_serialization():
    """Test that canonical serialization produces consistent output."""
    print("Testing canonical serialization...")
    
    # Two dicts with same content but different key order
    data1 = {'z': 1, 'a': 2, 'm': 3}
    data2 = {'a': 2, 'm': 3, 'z': 1}
    
    canonical1 = serialize_nbt_canonical('test', data1)
    canonical2 = serialize_nbt_canonical('test', data2)
    
    assert canonical1 == canonical2, "Canonical serialization should produce same bytes"
    print("  Canonical serialization OK")


def test_region_file_parsing(region_path: Path):
    """Test parsing a real region file."""
    print(f"Testing region file parsing: {region_path.name}")
    
    region = RegionFile(region_path)
    chunk_count = region.chunk_count()
    print(f"  Found {chunk_count} chunks")
    
    # Parse first few chunks
    chunks_parsed = 0
    for x, z, chunk in region.iter_chunks():
        if chunks_parsed >= 3:
            break
        
        name, nbt = chunk.parse_nbt()
        print(f"  Chunk ({x}, {z}): root='{name}', keys={list(nbt.keys())[:5]}...")
        chunks_parsed += 1
    
    return chunk_count


def test_chunk_roundtrip(region_path: Path):
    """Test full chunk round-trip: decompress -> parse -> serialize -> recompress."""
    print(f"Testing chunk round-trip: {region_path.name}")
    
    region = RegionFile(region_path)
    
    success_count = 0
    fail_count = 0
    
    for x, z, chunk in region.iter_chunks():
        try:
            # Decompress and parse
            name, nbt = chunk.parse_nbt()
            
            # Serialize back (uncompressed for comparison)
            from mcbackup.nbt import NBTWriter
            stream = io.BytesIO()
            writer = NBTWriter(stream)
            writer.write_named_tag(name, nbt)
            reserialized = stream.getvalue()
            
            # Parse again and compare
            stream2 = io.BytesIO(reserialized)
            reader = NBTReader(stream2)
            name2, nbt2 = reader.read_named_tag()
            
            if not nbt_equals(nbt, nbt2):
                print(f"  WARNING: Chunk ({x}, {z}) NBT mismatch after round-trip")
                fail_count += 1
            else:
                success_count += 1
                
        except Exception as e:
            print(f"  ERROR: Chunk ({x}, {z}): {e}")
            fail_count += 1
    
    print(f"  Round-trip: {success_count} OK, {fail_count} failed")
    return success_count, fail_count


def test_block_palette_decoding(region_path: Path):
    """Test block palette decoding (Phase 5 feature)."""
    print(f"Testing block palette decoding: {region_path.name}")
    
    region = RegionFile(region_path)
    
    total_blocks = set()
    chunks_with_blocks = 0
    
    for x, z, chunk in region.iter_chunks():
        name, nbt = chunk.parse_nbt()
        
        # Try to decode blocks
        palette = get_chunk_block_palette(nbt)
        if palette:
            chunks_with_blocks += 1
            total_blocks.update(palette)
        
        if chunks_with_blocks >= 5:
            break
    
    print(f"  Decoded {chunks_with_blocks} chunks")
    print(f"  Found {len(total_blocks)} unique block states")
    if total_blocks:
        sample = list(total_blocks)[:5]
        for block in sample:
            print(f"    - {block}")
    
    return len(total_blocks)


def find_sample_region() -> Path:
    """Find a sample region file for testing."""
    base = Path(__file__).parent.parent / 'Sample Worlds'
    
    # Try vanilla world first (simpler)
    vanilla = base / 'Miscellaneous' / 'vanilla' / 'World 1' / 'region'
    if vanilla.exists():
        mcas = list(vanilla.glob('*.mca'))
        if mcas:
            return mcas[0]
    
    # Fall back to any .mca file
    for mca in base.rglob('*.mca'):
        return mca
    
    raise FileNotFoundError("No sample region files found")


def main():
    """Run all Phase 0 validation tests."""
    import argparse
    
    parser = argparse.ArgumentParser(description='Phase 0: Reversibility Validation Tests')
    parser.add_argument('mca_file', nargs='?', type=Path, default=None,
                        help='Path to .mca file to test (optional, auto-detects if not provided)')
    parser.add_argument('--skip-unit', action='store_true',
                        help='Skip NBT unit tests')
    args = parser.parse_args()
    
    print("=" * 60)
    print("Phase 0: Reversibility Validation Tests")
    print("=" * 60)
    print()
    
    # NBT unit tests
    if not args.skip_unit:
        test_nbt_primitives()
        test_nbt_arrays()
        test_nbt_nested()
        test_nbt_compression()
        test_canonical_serialization()
        print()
    
    # Region file tests
    try:
        if args.mca_file:
            if not args.mca_file.exists():
                raise FileNotFoundError(f"File not found: {args.mca_file}")
            region_path = args.mca_file
        else:
            region_path = find_sample_region()
        
        print(f"Using region file: {region_path}")
        print()
        
        test_region_file_parsing(region_path)
        print()
        
        success, fail = test_chunk_roundtrip(region_path)
        print()
        
        test_block_palette_decoding(region_path)
        print()
        
        print("=" * 60)
        if fail == 0:
            print("All tests PASSED!")
        else:
            print(f"Tests completed with {fail} failures")
        print("=" * 60)
        
    except FileNotFoundError as e:
        print(f"WARNING: {e}")
        print("Skipping region file tests (no sample data)")
        print()
        if not args.skip_unit:
            print("NBT unit tests PASSED!")


if __name__ == '__main__':
    main()
