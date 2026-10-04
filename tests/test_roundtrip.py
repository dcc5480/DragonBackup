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

from dragonbackup.nbt import (
    parse_nbt, serialize_nbt, serialize_nbt_canonical,
    nbt_equals, ByteArray, IntArray, LongArray,
    NBTReader, NBTWriter, TagType
)
from dragonbackup.region import RegionFile, CompressionType
from dragonbackup.canonical import (
    decode_chunk_blocks, get_chunk_block_palette,
    canonicalize_chunk, CanonicalConfig,
    encode_chunk_sections, pack_long_array, unpack_long_array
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
            from dragonbackup.nbt import NBTWriter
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


def test_block_encode_decode_roundtrip(region_path: Path):
    """Test block-level encode/decode round-trip (Phase 6 feature)."""
    print(f"Testing block encode/decode round-trip: {region_path.name}")
    
    region = RegionFile(region_path)
    
    success_count = 0
    fail_count = 0
    modern_count = 0
    legacy_palette_count = 0
    legacy_numeric_count = 0
    
    for x, z, chunk in region.iter_chunks():
        try:
            name, nbt = chunk.parse_nbt()
            
            # Decode all sections
            sections = decode_chunk_blocks(nbt)
            if not sections:
                continue
            
            # Track format versions
            for section in sections:
                if section.format_version == "modern":
                    modern_count += 1
                elif section.format_version == "legacy_palette":
                    legacy_palette_count += 1
                elif section.format_version == "legacy_numeric":
                    legacy_numeric_count += 1
            
            # Encode sections back to NBT
            encoded_nbt = encode_chunk_sections(sections, nbt)
            
            # Decode the encoded NBT again
            sections2 = decode_chunk_blocks(encoded_nbt)
            
            # Compare section by section
            if len(sections) != len(sections2):
                print(f"  WARNING: Chunk ({x}, {z}): section count mismatch {len(sections)} vs {len(sections2)}")
                fail_count += 1
                continue
            
            section_match = True
            for s1, s2 in zip(sorted(sections, key=lambda s: s.y), 
                              sorted(sections2, key=lambda s: s.y)):
                if s1.y != s2.y:
                    section_match = False
                    break
                
                # Compare palette-based sections
                if s1.block_states and s2.block_states:
                    if s1.block_states != s2.block_states:
                        section_match = False
                        break
                
                # Compare pre-1.13 sections
                if s1.legacy_blocks and s2.legacy_blocks:
                    if s1.legacy_blocks.blocks != s2.legacy_blocks.blocks:
                        section_match = False
                        break
                    if s1.legacy_blocks.data != s2.legacy_blocks.data:
                        section_match = False
                        break
            
            if section_match:
                success_count += 1
            else:
                print(f"  WARNING: Chunk ({x}, {z}): block data mismatch after round-trip")
                fail_count += 1
                
        except Exception as e:
            print(f"  ERROR: Chunk ({x}, {z}): {e}")
            fail_count += 1
    
    print(f"  Formats found: modern={modern_count}, legacy_palette={legacy_palette_count}, legacy_numeric={legacy_numeric_count}")
    print(f"  Block round-trip: {success_count} OK, {fail_count} failed")
    return success_count, fail_count


def test_pack_unpack_roundtrip():
    """Test pack/unpack long array round-trip for various bit sizes."""
    print("Testing pack/unpack long array round-trip...")
    
    for bits in [4, 5, 6, 7, 8, 12, 15]:
        max_val = (1 << bits) - 1
        # Create test data with various values
        test_data = [(i * 17) % (max_val + 1) for i in range(4096)]
        
        # Pack and unpack
        packed = pack_long_array(test_data, bits)
        unpacked = unpack_long_array(packed, bits, 4096)
        
        if test_data != unpacked:
            print(f"  FAIL: {bits}-bit pack/unpack mismatch")
            # Find first mismatch
            for i, (a, b) in enumerate(zip(test_data, unpacked)):
                if a != b:
                    print(f"    First mismatch at index {i}: expected {a}, got {b}")
                    break
            return False
    
    print("  Pack/unpack OK for all bit sizes")
    return True


def main():
    """Run all Phase 0 validation tests."""
    import argparse
    
    parser = argparse.ArgumentParser(
        description='Phase 0: Reversibility Validation Tests',
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="""
Examples:
  python tests/test_roundtrip.py path/to/region.mca
  python tests/test_roundtrip.py path/to/region.mca --skip-unit
"""
    )
    parser.add_argument('mca_file', type=Path,
                        help='Path to .mca file to test')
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
        test_pack_unpack_roundtrip()
        print()
    
    # Region file tests
    if not args.mca_file.exists():
        print(f"ERROR: File not found: {args.mca_file}")
        sys.exit(1)
    
    region_path = args.mca_file
    print(f"Using region file: {region_path}")
    print()
    
    test_region_file_parsing(region_path)
    print()
    
    success, fail = test_chunk_roundtrip(region_path)
    print()
    
    test_block_palette_decoding(region_path)
    print()
    
    # Phase 6 block-level round-trip test
    block_success, block_fail = test_block_encode_decode_roundtrip(region_path)
    print()
    
    total_fail = fail + block_fail
    print("=" * 60)
    if total_fail == 0:
        print("All tests PASSED!")
    else:
        print(f"Tests completed with {total_fail} failures")
    print("=" * 60)


if __name__ == '__main__':
    main()
