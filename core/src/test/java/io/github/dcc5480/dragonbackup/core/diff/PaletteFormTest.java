package io.github.dcc5480.dragonbackup.core.diff;

import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Block palettes in one form (store format 12, Level2.FORM_26): 26.1 writes block states as
 * names and {id, properties}; diffs hold them as {Name} and {Properties, Name}, the form before,
 * so a chunk crossing into 26.x diffs as what changed in it. Each chunk is checked on the real
 * 26.3 chunks of the corpus, its earlier form made from it (as 1.21.11 writes: properties, then
 * name, properties in the same order).
 */
class PaletteFormTest {
    static List<Path> chunks26() throws IOException {
        try (Stream<Path> s = Files.list(DiffTest.CORPUS.resolve("26.3").resolve("chunks"))) {
            return s.filter(p -> p.getFileName().toString().contains("_region_")).sorted().collect(Collectors.toList());
        }
    }

    static byte[] raw(byte[] blob) throws IOException {
        return Compression.decompressChunk(blob);
    }

    static byte[] blob(byte[] raw, int type) {
        return Compression.compressChunk(raw, type);
    }

    /** The chunk as it was before 26.1 (block palettes as {Name}, {Properties, Name}). */
    static byte[] earlierForm(byte[] raw26) throws IOException {
        Nbt.Root root = Nbt.parse(raw26);
        assertEquals(Level2.FORM_26, Level2.paletteForm(root.value));
        Level2.toNamed(root.value);
        assertEquals(Level2.FORM_AS_IS, Level2.paletteForm(root.value));
        return Nbt.write(root.name, root.value);
    }

    /** The chunk with one small change (its LastUpdate), as a later save. */
    static byte[] later(byte[] raw, long by) throws IOException {
        Nbt.Root root = Nbt.parse(raw);
        Object lu = root.value.get("LastUpdate");
        assertTrue(lu instanceof Long, "a chunk without a LastUpdate long");
        root.value.put("LastUpdate", (Long) lu + by);
        return Nbt.write(root.name, root.value);
    }

    /** A diff as engines before store format 12's palette forms made it (tag 0x02). */
    static Diff olderDiff(byte[] fromRaw, byte[] toRaw) throws IOException {
        Map<String, Object> a = Level2.canonicalize(Nbt.parse(fromRaw).value, true);
        Map<String, Object> b = Level2.canonicalize(Nbt.parse(toRaw).value, true);
        Diff d = new Diff(":0", DiffEngine.diff(a, b));
        Diff stored = DiffCodec.deserialize(DiffCodec.serialize(d));
        assertFalse(stored.namedPalettes);
        assertEquals(DiffDictionaries.COMPACT_TAG, stored.serialized[0] & 0xFF);
        return stored;
    }

    static Diff newDiff(byte[] baseBlob, List<Diff> chain, byte[] toRaw, int type) throws IOException {
        ChunkDiffs.VerifyStats stats = new ChunkDiffs.VerifyStats();
        Diff d = ChunkDiffs.computeChunkDiff(ChunkDiffs.replay(baseBlob, chain), baseBlob, blob(toRaw, type), toRaw, ":0", stats);
        assertNotNull(d, "diff rejected by its check: " + stats.mismatch + " mismatched, " + stats.error + " errors");
        Diff stored = DiffCodec.deserialize(d.serialized);
        assertTrue(stored.namedPalettes);
        assertEquals(DiffDictionaries.NAMED_TAG, stored.serialized[0] & 0xFF);
        return stored;
    }

    static List<Diff> chain(Diff... diffs) {
        return new ArrayList<>(Arrays.asList(diffs));
    }

    @TestFactory
    Stream<DynamicTest> chunksCrossingInto26DiffAsWhatChanged() throws IOException {
        return chunks26().stream().map(p -> DynamicTest.dynamicTest(p.getFileName().toString(), () -> {
            byte[] blob26 = Files.readAllBytes(p);
            int type = blob26[4] & 0xFF;
            byte[] raw26 = raw(blob26);
            byte[] before = earlierForm(raw26);
            byte[] beforeBlob = blob(before, type);

            // Only the palettes' form differs: nothing to diff; the version's form goes with it.
            Diff crossing = newDiff(beforeBlob, chain(), raw26, type);
            assertTrue(crossing.ops.isEmpty(), crossing.ops.size() + " operations");
            assertEquals(Level2.FORM_26, crossing.paletteForm);
            assertArrayEquals(raw26, ChunkDiffs.rebuildRaw(beforeBlob, chain(crossing)));
            assertArrayEquals(blob26, ChunkDiffs.rebuildBlob(beforeBlob, chain(crossing)));

            // Back again (a world opened in 26.x, then restored and played in 1.21): exact too.
            Diff back = newDiff(blob26, chain(), before, type);
            assertEquals(Level2.FORM_AS_IS, back.paletteForm);
            assertTrue(back.ops.isEmpty(), back.ops.size() + " operations");
            assertArrayEquals(before, ChunkDiffs.rebuildRaw(blob26, chain(back)));
        }));
    }

    @Test
    void aChainAnOlderEngineWroteGoesOnWithPaletteForms() throws IOException {
        for (Path p : chunks26()) {
            byte[] blob26 = Files.readAllBytes(p);
            int type = blob26[4] & 0xFF;
            byte[] raw26 = raw(blob26);
            byte[] before = earlierForm(raw26);
            byte[] beforeBlob = blob(before, type);

            // 1.21 versions diffed by an older engine, then the crossing by this one.
            byte[] before2 = later(before, 1);
            Diff old1 = olderDiff(before, before2);
            assertArrayEquals(before2, ChunkDiffs.rebuildRaw(beforeBlob, chain(old1)));
            byte[] after = later(raw26, 7);
            Diff crossing = newDiff(beforeBlob, chain(old1), after, type);
            assertTrue(crossing.ops.size() <= 1, crossing.ops.size() + " operations");  // LastUpdate only
            assertArrayEquals(after, ChunkDiffs.rebuildRaw(beforeBlob, chain(old1, crossing)));
            Diff next = newDiff(beforeBlob, chain(old1, crossing), later(raw26, 9), type);
            assertArrayEquals(later(raw26, 9), ChunkDiffs.rebuildRaw(beforeBlob, chain(old1, crossing, next)));

            // 26.x versions an older engine diffed (palettes as written), then this one's.
            byte[] a2 = later(raw26, 1);
            Diff old26 = olderDiff(raw26, a2);
            Diff named = newDiff(blob26, chain(old26), later(raw26, 2), type);
            assertArrayEquals(later(raw26, 2), ChunkDiffs.rebuildRaw(blob26, chain(old26, named)));
            ChunkDiffs.ChainState state = ChunkDiffs.replay(blob26, chain(old26, named));
            assertArrayEquals(later(raw26, 2), state.raw());
            // An empty diff on it keeps the chain's form.
            ChunkDiffs.VerifyStats stats = new ChunkDiffs.VerifyStats();
            Diff empty = ChunkDiffs.emptyChunkDiff(state, later(raw26, 2), ":0", stats);
            assertNotNull(empty);
            Diff emptyStored = DiffCodec.deserialize(empty.serialized);
            assertTrue(emptyStored.namedPalettes);
            assertArrayEquals(later(raw26, 2), ChunkDiffs.rebuildRaw(blob26, chain(old26, named, emptyStored)));

            // A diff without forms after one with them: refused, not replayed wrong.
            assertThrows(IOException.class, () -> ChunkDiffs.rebuildRaw(blob26, chain(named, old26)));
        }
    }

    @Test
    void onlyExact26FormsAreConverted() throws IOException {
        for (Path p : chunks26()) {
            if (checkedFormsOf(raw(Files.readAllBytes(p)))) {
                return;
            }
        }
        throw new AssertionError("no chunk with a compound palette in the corpus");
    }

    /** Whether the chunk had a compound palette to check with. */
    private static boolean checkedFormsOf(byte[] raw26) throws IOException {
        Nbt.Root root = Nbt.parse(raw26);
        Map<String, Object> copy = io.github.dcc5480.dragonbackup.core.nbt.NbtCopy.deepCopyMap(root.value);
        assertEquals(Level2.FORM_26, Level2.paletteForm(copy));
        Level2.toNamed(copy);
        Level2.fromNamed(copy);
        assertArrayEquals(raw26, Nbt.write(root.name, copy));
        // A pre-1.18 chunk (Level) and one with an entry of another shape: as they are.
        Map<String, Object> level = DiffTest.map("Level", root.value);
        assertEquals(Level2.FORM_AS_IS, Level2.paletteForm(level));
        @SuppressWarnings("unchecked")
        List<Object> sections = (List<Object>) root.value.get("sections");
        for (Object s : sections) {
            @SuppressWarnings("unchecked")
            Map<String, Object> bs = (Map<String, Object>) ((Map<String, Object>) s).get("block_states");
            if (bs != null && bs.get("palette") instanceof List) {
                @SuppressWarnings("unchecked")
                List<Object> palette = (List<Object>) bs.get("palette");
                if (palette.get(0) instanceof Map) {
                    palette.set(0, DiffTest.map("id", "minecraft:stone"));  // {id} alone: not a form 26.1 writes
                    assertEquals(Level2.FORM_AS_IS, Level2.paletteForm(root.value));
                    return true;
                }
            }
        }
        return false;
    }

    @Test
    void olderEnginesCannotMistakeANamedDiff() throws IOException {
        Diff d = new Diff(":3", Collections.emptyList());
        d.namedPalettes = true;
        d.paletteForm = Level2.FORM_26;
        byte[] stored = DiffCodec.serialize(d);
        assertEquals(DiffDictionaries.NAMED_TAG, stored[0] & 0xFF);
        Diff back = DiffCodec.deserialize(stored);
        assertTrue(back.namedPalettes && back.compact);
        assertEquals(Level2.FORM_26, back.paletteForm);
        assertEquals(3, (int) DiffCodec.baseVersion(stored));
    }
}
