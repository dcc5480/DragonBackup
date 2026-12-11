"""docs/store-layout.md is what tools/store_layout.py writes from the stores it makes (an
ordinary sample and the edge cases): the tables, keys, value forms, row forms and folders a
store has, each described in the tool, so a change to them fails here until the page is
written again (python3 tools/store_layout.py). A key the engine names that no sample shows
fails too, unless the tool says why."""
import os
import zlib

import java_cli
import pytest

import store_layout


@pytest.mark.skipif(os.name == 'nt' or (hasattr(os, 'geteuid') and os.geteuid() == 0),
                    reason='Windows records no file modes, and the file not readable needs permissions that bind')
def test_the_store_layout_page_is_up_to_date(monkeypatch):
    # The engine as the mods run it: without the settings conftest gives the other tests.
    monkeypatch.setattr(java_cli, 'DEFAULT_JVM_ARGS', [])
    text = store_layout.generate()
    current = store_layout.OUT.read_text(encoding='utf-8') if store_layout.OUT.exists() else ''
    assert current == text, 'docs/store-layout.md is out of date: run python3 tools/store_layout.py'


def test_a_column_the_tool_does_not_describe_is_reported():
    tables = [('chunks', [('region_id', 'INTEGER', True), ('new_column', 'BLOB', False)], [])]
    problems = store_layout.check_schema(tables)
    assert 'chunks.new_column: describe it in TABLES or COLUMNS' in problems
    # A table that came after format 1 must give its format too.
    assert 'new_table: give the format it came with in SINCE' in store_layout.check_schema([('new_table', [], [])])


def test_the_format_history_runs_to_the_current_format():
    history = store_layout.format_history()
    assert [n for n, _ in history] == list(range(1, len(history) + 1))
    assert all(text for _, text in history)


def test_references_are_shown_by_form():
    assert [store_layout.form(v) for v in (7, 'D:12:3', 'R:4', 'RD:5:2', None, True)] == ['N', 'D:N:N', 'R:N', 'RD:N:N', 'null', 'true']


def test_jar_group_entries_are_read_by_form():
    """A group's meta as JarGroups.Meta.encode writes it: count, forms, two columns of
    lengths, 12 bytes each, bases (ref + 1, 0: none) and jump steps."""
    forms, bases = [0, 6, 253, 254, 255, 6], [0, 0, 0, 0, 0, 3]
    raw = bytes([len(forms)]) + bytes(forms) + bytes([200, 1] * len(forms)) + bytes(len(forms))
    raw += bytes(12 * len(forms)) + bytes(bases) + bytes(len(forms))
    meta = zlib.compressobj(9, zlib.DEFLATED, -15)
    meta = meta.compress(raw) + meta.flush()
    assert list(store_layout.jar_entry_forms(meta)) == ['stored', 'level', 'pending', 'erased', 'verbatim', 'diff']
