"""docs/store-layout.md is what tools/store_layout.py writes from the stores it makes: the
tables, keys and folders a store has, each described in the tool, so a change to them
fails here until the page is written again (python3 tools/store_layout.py)."""
import os

import java_cli
import pytest

import store_layout


@pytest.mark.skipif(os.name == 'nt', reason='Windows records no file modes, so its payloads differ from the page')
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
