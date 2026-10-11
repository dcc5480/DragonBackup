"""The test library's NBT (tools/mcdata) parses and writes byte-exactly: tests build worlds
and change chunks with it, so a difference would show up as an engine bug. (The engine's
own NBT is tested in DiffTest.java.)"""
import math
import struct
import zlib

import pytest
from conftest import corpus_chunks, corpus_files, ids

from mcdata.chunks import decompress_chunk_blob
from mcdata.nbt import (
    Byte, EmptyList, Float, Int, Long, RawString, Short, TagType,
    decode_mutf8, decompress_nbt_container, compress_nbt_container, encode_mutf8,
    nbt_equals, parse_nbt, serialize_nbt,
)


@pytest.mark.parametrize('path', corpus_chunks(), ids=ids(corpus_chunks()))
def test_chunk_roundtrip_is_byte_exact(path):
    raw = decompress_chunk_blob(path.read_bytes())
    name, value = parse_nbt(raw, compressed=False)
    assert serialize_nbt(name, value, compress=False) == raw


@pytest.mark.parametrize('path', corpus_files(), ids=ids(corpus_files()))
def test_nbt_file_roundtrip_including_compression(path):
    data = path.read_bytes()
    raw, container = decompress_nbt_container(data)
    name, value = parse_nbt(raw, compressed=False)
    written = compress_nbt_container(serialize_nbt(name, value, compress=False), container)
    if 'ng' in zlib.ZLIB_RUNTIME_VERSION:
        # zlib-ng (Python 3.14 on Windows) deflates to other, equally valid bytes than the zlib
        # Minecraft's files were written with.
        assert decompress_nbt_container(written) == (raw, container)
    else:
        assert written == data


def test_scalar_types_are_preserved():
    value = {'b': Byte(5), 's': Short(5), 'i': Int(5), 'l': Long(5), 'f': Float(0.5), 'd': 0.5}
    raw = serialize_nbt('', value, compress=False)
    _, parsed = parse_nbt(raw, compressed=False)
    assert [type(parsed[k]) for k in 'bsilf'] == [Byte, Short, Int, Long, Float]
    assert type(parsed['d']) is float
    assert serialize_nbt('', parsed, compress=False) == raw


def test_typed_lists_and_empty_lists():
    value = {'rot': [Float(1.5), Float(-2.0)], 'gw': [Int(1), Int(2)], 'empty': EmptyList(TagType.COMPOUND)}
    raw = serialize_nbt('', value, compress=False)
    _, parsed = parse_nbt(raw, compressed=False)
    assert isinstance(parsed['empty'], EmptyList) and parsed['empty'].elem_type == TagType.COMPOUND
    assert all(type(v) is Int for v in parsed['gw'])
    assert serialize_nbt('', parsed, compress=False) == raw


def test_key_order_is_preserved():
    value = {'z': Int(1), 'a': Int(2), 'm': Int(3)}
    _, parsed = parse_nbt(serialize_nbt('', value, compress=False), compressed=False)
    assert list(parsed) == ['z', 'a', 'm']


@pytest.mark.parametrize('text', ['plain', 'café', 'emoji \U0001F600 end', 'nul\x00inside', '中文'])
def test_modified_utf8_roundtrip(text):
    encoded = encode_mutf8(text)
    assert b'\x00' not in encoded
    assert decode_mutf8(encoded) == text


def test_modified_utf8_matches_java_encoding():
    # Java writes U+1F600 as a surrogate pair of two 3-byte sequences, NUL as C0 80.
    assert encode_mutf8('\U0001F600') == b'\xed\xa0\xbd\xed\xb8\x80'
    assert encode_mutf8('\x00') == b'\xc0\x80'


@pytest.mark.parametrize('raw', [b'\xff\xfe', b'\xf0\x9f\x98\x80', b'a\x00b'])
def test_undecodable_strings_keep_original_bytes(raw):
    value = decode_mutf8(raw)
    assert isinstance(value, RawString)
    assert encode_mutf8(value) == raw


def test_float_bit_patterns_are_distinguished():
    assert not nbt_equals(0.0, -0.0)
    assert not nbt_equals(Float(0.0), Float(-0.0))
    nan = struct.unpack('>d', b'\x7f\xf8\x00\x00\x00\x00\x00\x01')[0]
    assert math.isnan(nan) and nbt_equals(nan, nan)


def test_type_changes_are_not_equal():
    assert not nbt_equals(Int(5), Byte(5))
    assert not nbt_equals({'a': Int(1), 'b': Int(2)}, {'b': Int(2), 'a': Int(1)})
