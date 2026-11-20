package io.github.dcc5480.dragonbackup.core.diff;

import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.nbt.NbtList;
import io.github.dcc5480.dragonbackup.core.nbt.RawString;
import io.github.dcc5480.dragonbackup.core.nbt.UntypedInt;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * "Level 2" chunk canonicalization for palette-based block storage (1.13+).
 *
 * <p>Each section's packed palette indices are replaced by {@code block_hashes}, a
 * 4096-entry long array holding a 64-bit hash of every block state, so that block edits
 * diff as index changes independent of the palette order. The packed array is kept as an
 * empty placeholder (so key order is preserved) and {@link #reencode} packs it again from
 * the (possibly diffed) palette. 1.18+ biomes are handled the same way.
 */
public final class Level2 {
    private Level2() {
    }

    /** First data version (20w17a) whose section BlockStates never split entries across longs. */
    public static final int PADDED_PACKING_DATA_VERSION = 2529;

    static final String BLOCK_HASHES = "block_hashes";
    static final String BIOME_HASHES = "biome_hashes";
    static final String BLOCK_COLLISION = "_block_hash_collision";
    static final String BIOME_COLLISION = "_biome_hash_collision";

    /** Keys added while working on parsed NBT; never diffed. */
    static final Set<String> INTERNAL_KEYS = new HashSet<>();

    static {
        INTERNAL_KEYS.add(BLOCK_COLLISION);
        INTERNAL_KEYS.add(BIOME_COLLISION);
        INTERNAL_KEYS.add("_hash_to_block");
        INTERNAL_KEYS.add("_hash_to_biome");
        INTERNAL_KEYS.add("_biome_format");
    }

    private static final long PLAINS_HASH = hashString("minecraft:plains");

    // ------------------------------------------------------------------------------
    // Python truthiness and dict.get helpers
    // ------------------------------------------------------------------------------

    /** Python truthiness of an NBT value. */
    static boolean truthy(Object v) {
        if (v == null) {
            return false;
        }
        if (v instanceof Map) {
            return !((Map<?, ?>) v).isEmpty();
        }
        if (v instanceof List) {
            return !((List<?>) v).isEmpty();
        }
        if (v instanceof String) {
            return !((String) v).isEmpty();
        }
        if (v instanceof RawString) {
            return ((RawString) v).raw.length > 0;
        }
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        if (v instanceof UntypedInt) {
            return ((UntypedInt) v).value != 0;
        }
        if (v instanceof Float || v instanceof Double) {
            return ((Number) v).doubleValue() != 0.0;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue() != 0;
        }
        // byte[]/int[]/long[] are always-true dataclass wrappers in the Python engine.
        return true;
    }

    /** d.get(a, d.get(b, dflt)). */
    static Object get2(Map<String, Object> d, String a, String b, Object dflt) {
        if (d.containsKey(a)) {
            return d.get(a);
        }
        if (d.containsKey(b)) {
            return d.get(b);
        }
        return dflt;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object o) {
        if (!(o instanceof Map)) {
            throw new IllegalStateException("Expected a compound, got " + (o == null ? "None" : o.getClass().getSimpleName()));
        }
        return (Map<String, Object>) o;
    }

    static boolean usesPaddedPacking(Map<String, Object> nbt) {
        Object dv = nbt.get("DataVersion");
        if (dv == null) {
            return false;
        }
        if (Nbt.isPyInt(dv)) {
            return toLong(dv) >= PADDED_PACKING_DATA_VERSION;
        }
        if (dv instanceof Float || dv instanceof Double) {
            return (long) ((Number) dv).doubleValue() >= PADDED_PACKING_DATA_VERSION;
        }
        return false;
    }

    static long toLong(Object v) {
        if (v instanceof UntypedInt) {
            return ((UntypedInt) v).value;
        }
        if (v instanceof Boolean) {
            return (Boolean) v ? 1 : 0;
        }
        return ((Number) v).longValue();
    }

    /** Level compound: nbt.get('Level', nbt). */
    @SuppressWarnings("unchecked")
    static Object level(Map<String, Object> nbt) {
        return nbt.containsKey("Level") ? nbt.get("Level") : nbt;
    }

    // ------------------------------------------------------------------------------
    // Hashing of palette entries
    // ------------------------------------------------------------------------------

    static long hashString(String s) {
        return XXHash.xxh64(utf8Strict(s));
    }

    private static byte[] utf8Strict(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) {
                try {
                    java.nio.ByteBuffer bb = StandardCharsets.UTF_8.newEncoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .encode(java.nio.CharBuffer.wrap(s));
                    byte[] out = new byte[bb.remaining()];
                    bb.get(out);
                    return out;
                } catch (CharacterCodingException e) {
                    throw new IllegalStateException("Block state name is not encodable as UTF-8", e);
                }
            }
        }
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Python str() of an NBT value used inside a block state name. */
    static String pyStr(Object v) {
        if (v instanceof String) {
            return (String) v;
        }
        if (v instanceof RawString) {
            return v.toString();
        }
        if (v instanceof Double || v instanceof Float) {
            return PyRepr.floatRepr(((Number) v).doubleValue());
        }
        if (v instanceof Boolean) {
            return (Boolean) v ? "True" : "False";
        }
        if (Nbt.isPyInt(v)) {
            return Long.toString(toLong(v));
        }
        throw new IllegalStateException("Unsupported value in block state: " + (v == null ? "None" : v.getClass().getSimpleName()));
    }

    /** Hash of a block state compound: xxh64 of "Name[k=v,...]" (properties sorted). */
    /**
     * Minecraft 26.1 writes block states as {id, properties} rather than {Name, Properties},
     * and one without properties as just its name (a string); a list that mixes strings
     * and compounds stores each string wrapped as {"": name}. All forms of the same block
     * state hash alike.
     */
    static long hashBlockState(Object entryObj) {
        if (entryObj instanceof Map && ((Map<?, ?>) entryObj).size() == 1 && ((Map<?, ?>) entryObj).containsKey("")) {
            entryObj = ((Map<?, ?>) entryObj).get("");
        }
        if (entryObj instanceof String) {
            return hashString((String) entryObj);
        }
        Map<String, Object> entry = asMap(entryObj);
        Object name = entry.containsKey("Name") ? entry.get("Name") : entry.containsKey("id") ? entry.get("id") : "minecraft:air";
        Object props = entry.containsKey("Properties") ? entry.get("Properties") : entry.get("properties");
        String canonical;
        if (truthy(props)) {
            Map<String, Object> p = asMap(props);
            List<String> keys = new ArrayList<>(p.keySet());
            keys.sort(PyRepr::compareCodePoints);
            StringBuilder sb = new StringBuilder(pyStr(name)).append('[');
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(keys.get(i)).append('=').append(pyStr(p.get(keys.get(i))));
            }
            canonical = sb.append(']').toString();
        } else {
            canonical = pyStr(name);
        }
        return hashString(canonical);
    }

    static long hashBiome(Object biome) {
        if (biome instanceof String) {
            return hashString((String) biome);
        }
        if (biome instanceof RawString) {
            return hashString(biome.toString());
        }
        throw new IllegalStateException("Biome palette entry is not a string");
    }

    // ------------------------------------------------------------------------------
    // Palette index packing
    // ------------------------------------------------------------------------------

    /** Python (n).bit_length() for n >= -1. */
    static int bitLength(long n) {
        if (n < 0) {
            n = -n;
        }
        return 64 - Long.numberOfLeadingZeros(n);
    }

    static long[] longData(Object v) {
        if (v instanceof long[]) {
            return (long[]) v;
        }
        if (v instanceof int[]) {
            int[] a = (int[]) v;
            long[] out = new long[a.length];
            for (int i = 0; i < a.length; i++) {
                out[i] = a[i];
            }
            return out;
        }
        if (v instanceof byte[]) {
            byte[] a = (byte[]) v;
            long[] out = new long[a.length];
            for (int i = 0; i < a.length; i++) {
                out[i] = a[i] & 0xFF;
            }
            return out;
        }
        if (v instanceof List) {
            List<?> l = (List<?>) v;
            long[] out = new long[l.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = toLong(l.get(i));
            }
            return out;
        }
        throw new IllegalStateException("Packed palette data is not an array");
    }

    /** Decodes up to entryCount palette indices (unsigned values in longs). */
    static long[] decodeIndices(long[] arr, int bits, int entryCount, boolean padded) {
        if (arr.length == 0 || bits <= 0 || entryCount <= 0) {
            return new long[0];
        }
        long mask = bits >= 64 ? -1L : (1L << bits) - 1;
        if (padded) {
            int perLong = Math.max(1, 64 / bits);
            int count = (int) Math.min(entryCount, (long) arr.length * perLong);
            long[] out = new long[count];
            for (int i = 0; i < count; i++) {
                long word = arr[i / perLong];
                int shift = (i % perLong) * bits;
                out[i] = (word >>> shift) & mask;
            }
            return out;
        }
        int count = (int) Math.min(entryCount, ((long) arr.length * 64) / bits);
        long[] out = new long[count];
        for (int i = 0; i < count; i++) {
            long bitPos = (long) i * bits;
            int idx = (int) (bitPos >>> 6);
            int offset = (int) (bitPos & 63);
            long v = arr[idx] >>> offset;
            if (offset + bits > 64 && idx + 1 < arr.length) {
                v |= arr[idx + 1] << (64 - offset);
            }
            out[i] = v & mask;
        }
        return out;
    }

    /** Packs palette indices; an empty input packs to a single zero long. */
    static long[] packIndices(int[] indices, int bits, boolean padded) {
        if (indices.length == 0) {
            return new long[]{0};
        }
        long mask = bits >= 64 ? -1L : (1L << bits) - 1;
        if (padded) {
            int perLong = Math.max(1, 64 / bits);
            int n = (indices.length + perLong - 1) / perLong;
            long[] out = new long[n];
            for (int i = 0; i < indices.length; i++) {
                out[i / perLong] |= (indices[i] & mask) << ((i % perLong) * bits);
            }
            return out;
        }
        long totalBits = (long) indices.length * bits;
        int n = (int) ((totalBits + 63) / 64);
        long[] out = new long[n];
        for (int i = 0; i < indices.length; i++) {
            long v = indices[i] & mask;
            long bitPos = (long) i * bits;
            int idx = (int) (bitPos >>> 6);
            int offset = (int) (bitPos & 63);
            out[idx] |= v << offset;
            if (offset + bits > 64) {
                out[idx + 1] |= v >>> (64 - offset);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------------------
    // Canonicalize / re-encode
    // ------------------------------------------------------------------------------

    static boolean chunkUsesLevel2(Map<String, Object> nbt) {
        Object lv = level(nbt);
        if (!(lv instanceof Map)) {
            return false;
        }
        Map<String, Object> level = asMap(lv);
        Object sections = get2(level, "Sections", "sections", new NbtList());
        if (!(sections instanceof List)) {
            return false;
        }
        for (Object s : (List<?>) sections) {
            if (!(s instanceof Map)) {
                continue;
            }
            Map<String, Object> section = asMap(s);
            Object palette = get2(section, "Palette", "palette", new NbtList());
            Object blockStates = section.get("BlockStates");
            if (truthy(palette) && truthy(blockStates)) {
                return true;
            }
            Object bs = section.get("block_states");
            if (bs instanceof Map) {
                Map<String, Object> bsc = asMap(bs);
                if (truthy(bsc.get("palette")) && truthy(bsc.get("data"))) {
                    return true;
                }
            }
            Object biomes = section.get("biomes");
            if (biomes instanceof Map) {
                Map<String, Object> bc = asMap(biomes);
                if (truthy(bc.get("palette")) && truthy(bc.get("data"))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Canonicalizes a freshly parsed chunk in place (canonicalize_chunk_level2). */
    public static Map<String, Object> canonicalize(Map<String, Object> nbt) {
        return canonicalize(nbt, false);
    }

    /**
     * With exactPalettes, a section whose palette names the same block state or biome twice
     * (Minecraft's upgrade of pre-1.18 chunks can write one) keeps its packed data: hashes do
     * not say which of the two entries a cell used. Only store format 4 chains replay this
     * way (see ChunkDiffs.exactPalettes); dragonbackup.chunk_diff does the same.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> canonicalize(Map<String, Object> nbt, boolean exactPalettes) {
        if (!chunkUsesLevel2(nbt)) {
            return nbt;
        }
        Map<String, Object> level = asMap(level(nbt));
        Object sectionsObj = get2(level, "Sections", "sections", new NbtList());
        boolean paddedLegacy = usesPaddedPacking(nbt);
        for (Object s : (List<Object>) sectionsObj) {
            Map<String, Object> section = asMap(s);
            Object palette = get2(section, "Palette", "palette", new NbtList());
            Object data = section.get("BlockStates");
            boolean isNew = false;
            if (!truthy(data) && section.containsKey("block_states")) {
                Object bs = section.get("block_states");
                if (bs instanceof Map) {
                    Map<String, Object> bsc = asMap(bs);
                    palette = bsc.containsKey("palette") ? bsc.get("palette") : new NbtList();
                    data = bsc.get("data");
                    isNew = true;
                }
            }
            if (truthy(palette) && truthy(data)) {
                boolean[] collision = new boolean[1];
                long[] hashes = decodeBlockHashes(palette, data, collision, isNew || paddedLegacy);
                if (!(collision[0] && exactPalettes)) {
                    section.put(BLOCK_HASHES, hashes);
                    if (collision[0]) {
                        section.put(BLOCK_COLLISION, Boolean.TRUE);
                    }
                    if (isNew) {
                        Map<String, Object> bsc = asMap(section.get("block_states"));
                        if (bsc.containsKey("data")) {
                            bsc.put("data", new long[0]);
                        }
                    } else if (section.containsKey("BlockStates")) {
                        section.put("BlockStates", new long[0]);
                    }
                }
            }
            Object biomes = section.get("biomes");
            if (biomes instanceof Map) {
                Map<String, Object> bc = asMap(biomes);
                if (bc.containsKey("palette") && bc.containsKey("data")) {
                    Object bp = bc.get("palette");
                    Object bd = bc.get("data");
                    if (truthy(bp) && truthy(bd)) {
                        boolean[] collision = new boolean[1];
                        long[] hashes = decodeBiomeHashes(bp, bd, collision);
                        if (!(collision[0] && exactPalettes)) {
                            section.put(BIOME_HASHES, hashes);
                            if (collision[0]) {
                                section.put(BIOME_COLLISION, Boolean.TRUE);
                            }
                            bc.put("data", new long[0]);
                        }
                    }
                }
            }
        }
        return nbt;
    }

    private static boolean hasDuplicates(long[] values) {
        Set<Long> seen = new HashSet<>();
        for (long v : values) {
            if (!seen.add(v)) {
                return true;
            }
        }
        return false;
    }

    static long[] decodeBlockHashes(Object paletteObj, Object blockStates, boolean[] collision, boolean padded) {
        long[] data = longData(blockStates);
        if (data.length == 0) {
            return new long[0];
        }
        List<?> palette = (List<?>) paletteObj;
        long[] paletteHashes = new long[palette.size()];
        for (int i = 0; i < paletteHashes.length; i++) {
            paletteHashes[i] = hashBlockState(palette.get(i));
        }
        collision[0] = hasDuplicates(paletteHashes);
        int size = palette.size();
        int bits = Math.max(4, bitLength(size - 1));
        long[] indices = decodeIndices(data, bits, 4096, padded);
        long[] out = new long[4096];
        for (int i = 0; i < 4096; i++) {
            long idx = i < indices.length ? indices[i] : 0;
            if (idx < 0 || idx >= size) {
                idx = 0;
            }
            out[i] = paletteHashes[(int) idx];
        }
        return out;
    }

    static long[] decodeBiomeHashes(Object paletteObj, Object dataObj, boolean[] collision) {
        long[] data = longData(dataObj);
        if (data.length == 0) {
            return new long[0];
        }
        List<?> palette = asList(paletteObj);
        long[] paletteHashes = new long[palette.size()];
        for (int i = 0; i < paletteHashes.length; i++) {
            paletteHashes[i] = hashBiome(palette.get(i));
        }
        collision[0] = hasDuplicates(paletteHashes);
        int size = palette.size();
        int bits = Math.max(1, bitLength(size - 1));
        long[] indices = decodeIndices(data, bits, 64, true);
        long[] out = new long[64];
        for (int i = 0; i < 64; i++) {
            if (i < indices.length) {
                long v = indices[i];
                out[i] = v >= 0 && v < size ? paletteHashes[(int) v] : PLAINS_HASH;
            } else {
                out[i] = PLAINS_HASH;
            }
        }
        return out;
    }

    static List<?> asList(Object o) {
        if (o instanceof List) {
            return (List<?>) o;
        }
        throw new IllegalStateException("Expected a list");
    }

    // ------------------------------------------------------------------------------
    // Block palette forms (Minecraft 26.1 renamed them)
    // ------------------------------------------------------------------------------

    /** A chunk's block palettes kept as they are (any version but 26.1's form, or a mix). */
    public static final int FORM_AS_IS = 0;
    /**
     * Every block palette of the chunk in 26.1's form, held as the form before it while
     * diffing: a state without properties written as its name (a string; {"": name} in a list
     * that also holds compounds), one with properties as {id, properties}, held as {Name} and
     * {Properties, Name} (1.13-1.21's form, in their order). So a chunk crossing into 26.x
     * diffs as what changed in it, not as every palette entry rewritten.
     */
    public static final int FORM_26 = 1;

    /** The block palettes of a 1.18+ chunk (sections[].block_states.palette), in order. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> paletteHolders(Map<String, Object> nbt) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (nbt.containsKey("Level") || !(nbt.get("sections") instanceof List)) {
            return out;
        }
        for (Object s : (List<Object>) nbt.get("sections")) {
            if (s instanceof Map && ((Map<String, Object>) s).get("block_states") instanceof Map) {
                Map<String, Object> bs = (Map<String, Object>) ((Map<String, Object>) s).get("block_states");
                if (bs.containsKey("palette")) {
                    out.add(bs);
                }
            }
        }
        return out;
    }

    private static boolean isText(Object v) {
        return v instanceof String || v instanceof RawString;
    }

    private static boolean keysAre(Map<?, ?> m, String... keys) {
        if (m.size() != keys.length) {
            return false;
        }
        int i = 0;
        for (Object k : m.keySet()) {
            if (!keys[i++].equals(k)) {
                return false;
            }
        }
        return true;
    }

    /**
     * FORM_26 if the chunk has block palettes and each is exactly in 26.1's form (every entry
     * a name; or compounds, each {"": name} or {id, properties} with properties not empty, at
     * least one of them the latter), so that {@link #toNamed} and {@link #fromNamed} give it
     * back byte for byte; else FORM_AS_IS. Only block palettes: biome palettes are names in
     * every version.
     */
    public static int paletteForm(Map<String, Object> nbt) {
        List<Map<String, Object>> holders = paletteHolders(nbt);
        if (holders.isEmpty()) {
            return FORM_AS_IS;
        }
        for (Map<String, Object> bs : holders) {
            Object palette = bs.get("palette");
            if (!(palette instanceof List) || ((List<?>) palette).isEmpty()) {
                return FORM_AS_IS;
            }
            List<?> entries = (List<?>) palette;
            if (isText(entries.get(0))) {
                for (Object e : entries) {
                    if (!isText(e)) {
                        return FORM_AS_IS;
                    }
                }
                continue;
            }
            boolean withProperties = false;
            for (Object e : entries) {
                if (!(e instanceof Map)) {
                    return FORM_AS_IS;
                }
                Map<?, ?> m = (Map<?, ?>) e;
                if (keysAre(m, "") && isText(m.get(""))) {
                    continue;
                }
                if (keysAre(m, "id", "properties") && isText(m.get("id")) && m.get("properties") instanceof Map
                        && !((Map<?, ?>) m.get("properties")).isEmpty()) {
                    withProperties = true;
                    continue;
                }
                return FORM_AS_IS;
            }
            if (!withProperties) {
                return FORM_AS_IS;  // 26.1 writes names alone as a list of strings
            }
        }
        return FORM_26;
    }

    /** A chunk in FORM_26: its block palettes put in the form before (see FORM_26), in place. */
    public static void toNamed(Map<String, Object> nbt) {
        for (Map<String, Object> bs : paletteHolders(nbt)) {
            List<?> entries = (List<?>) bs.get("palette");
            NbtList named = new NbtList(entries.size());
            for (Object e : entries) {
                Map<String, Object> entry = new java.util.LinkedHashMap<>();
                if (isText(e)) {
                    entry.put("Name", e);
                } else if (((Map<?, ?>) e).containsKey("")) {
                    entry.put("Name", ((Map<?, ?>) e).get(""));
                } else {
                    entry.put("Properties", ((Map<?, ?>) e).get("properties"));
                    entry.put("Name", ((Map<?, ?>) e).get("id"));
                }
                named.add(entry);
            }
            bs.put("palette", named);
        }
    }

    /**
     * The inverse of {@link #toNamed}, in place: each block palette back in 26.1's form.
     * Throws if one is not as toNamed leaves palettes (a diff's check then fails, and the
     * chunk is stored whole).
     */
    public static void fromNamed(Map<String, Object> nbt) {
        for (Map<String, Object> bs : paletteHolders(nbt)) {
            Object palette = bs.get("palette");
            if (!(palette instanceof List) || ((List<?>) palette).isEmpty()) {
                throw new IllegalStateException("A block palette is not in the form diffs hold");
            }
            List<?> entries = (List<?>) palette;
            boolean withProperties = false;
            for (Object e : entries) {
                if (!(e instanceof Map)) {
                    throw new IllegalStateException("A block palette entry is not a compound");
                }
                Map<?, ?> m = (Map<?, ?>) e;
                if (keysAre(m, "Properties", "Name") && isText(m.get("Name")) && m.get("Properties") instanceof Map
                        && !((Map<?, ?>) m.get("Properties")).isEmpty()) {
                    withProperties = true;
                } else if (!(keysAre(m, "Name") && isText(m.get("Name")))) {
                    throw new IllegalStateException("A block palette entry is not in the form diffs hold");
                }
            }
            NbtList out = new NbtList(entries.size());
            for (Object e : entries) {
                Map<?, ?> m = (Map<?, ?>) e;
                if (!withProperties) {
                    out.add(m.get("Name"));
                } else if (m.size() == 1) {
                    Map<String, Object> wrapped = new java.util.LinkedHashMap<>();
                    wrapped.put("", m.get("Name"));
                    out.add(wrapped);
                } else {
                    Map<String, Object> entry = new java.util.LinkedHashMap<>();
                    entry.put("id", m.get("Name"));
                    entry.put("properties", m.get("Properties"));
                    out.add(entry);
                }
            }
            bs.put("palette", out);
        }
    }

    /** {@link #reencode}, the block palettes first put back in form (FORM_26: {@link #fromNamed}). */
    public static Map<String, Object> reencode(Map<String, Object> nbt, int form) {
        if (form == FORM_26) {
            fromNamed(nbt);
        } else if (form != FORM_AS_IS) {
            throw new IllegalStateException("Unknown block palette form " + form + " (a newer version of Dragon Backup wrote it)");
        }
        return reencode(nbt);
    }

    /** Packs block_hashes/biome_hashes back into palette indices (_reencode_blocks). */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> reencode(Map<String, Object> nbt) {
        Object lv = level(nbt);
        Map<String, Object> level = asMap(lv);
        Object sectionsObj = get2(level, "Sections", "sections", new NbtList());
        boolean paddedLegacy = usesPaddedPacking(nbt);
        if (!(sectionsObj instanceof List)) {
            return nbt;
        }
        for (Object s : (List<Object>) sectionsObj) {
            if (!(s instanceof Map)) {
                continue;
            }
            Map<String, Object> section = (Map<String, Object>) s;
            boolean isNew = section.get("block_states") instanceof Map;
            if (section.containsKey(BLOCK_HASHES)) {
                Object hashes = section.remove(BLOCK_HASHES);
                List<?> palette;
                if (isNew) {
                    Map<String, Object> bsc = asMap(section.get("block_states"));
                    palette = asList(bsc.containsKey("palette") ? bsc.get("palette") : new NbtList());
                } else {
                    palette = asList(get2(section, "Palette", "palette", new NbtList()));
                }
                long[] paletteHashes = new long[palette.size()];
                for (int i = 0; i < paletteHashes.length; i++) {
                    paletteHashes[i] = hashBlockState(palette.get(i));
                }
                int[] indices = mapToIndices(longData(hashes), paletteHashes);
                long[] packed = packIndices(indices, Math.max(4, bitLength(palette.size() - 1)), isNew || paddedLegacy);
                if (isNew) {
                    asMap(section.get("block_states")).put("data", packed);
                } else {
                    section.put("BlockStates", packed);
                }
            }
            if (section.containsKey(BIOME_HASHES)) {
                Object hashes = section.remove(BIOME_HASHES);
                Object biomes = section.containsKey("biomes") ? section.get("biomes") : new java.util.LinkedHashMap<String, Object>();
                Map<String, Object> bc = asMap(biomes);
                List<?> palette = asList(bc.containsKey("palette") ? bc.get("palette") : new NbtList());
                long[] paletteHashes = new long[palette.size()];
                for (int i = 0; i < paletteHashes.length; i++) {
                    paletteHashes[i] = hashBiome(palette.get(i));
                }
                int[] indices = mapToIndices(longData(hashes), paletteHashes);
                long[] packed = packIndices(indices, Math.max(1, bitLength(palette.size() - 1)), true);
                asMap(section.get("biomes")).put("data", packed);
            }
            for (String key : INTERNAL_KEYS) {
                section.remove(key);
            }
        }
        return nbt;
    }

    /**
     * Palette index of each hash. Palettes of up to 64 entries use the first matching
     * entry, larger ones the last (as numpy broadcasting vs a dict do in the Python
     * engine); unknown hashes map to index 0.
     */
    static int[] mapToIndices(long[] hashes, long[] paletteHashes) {
        int[] out = new int[hashes.length];
        if (paletteHashes.length == 0) {
            if (hashes.length > 0) {
                throw new IllegalStateException("Cannot re-encode blocks with an empty palette");
            }
            return out;
        }
        if (paletteHashes.length <= 64) {
            for (int i = 0; i < hashes.length; i++) {
                long h = hashes[i];
                int idx = 0;
                for (int p = 0; p < paletteHashes.length; p++) {
                    if (paletteHashes[p] == h) {
                        idx = p;
                        break;
                    }
                }
                out[i] = idx;
            }
            return out;
        }
        Map<Long, Integer> lookup = new HashMap<>();
        for (int p = 0; p < paletteHashes.length; p++) {
            lookup.put(paletteHashes[p], p);
        }
        for (int i = 0; i < hashes.length; i++) {
            Integer idx = lookup.get(hashes[i]);
            out[i] = idx == null ? 0 : idx;
        }
        return out;
    }

    /** Block palette of a section: Palette/palette, else block_states.palette. */
    static Object blockPalette(Map<String, Object> section) {
        Object palette = get2(section, "Palette", "palette", new NbtList());
        if (truthy(palette)) {
            return palette;
        }
        Object bs = section.get("block_states");
        if (bs instanceof Map) {
            Map<String, Object> bsc = asMap(bs);
            return bsc.containsKey("palette") ? bsc.get("palette") : new NbtList();
        }
        return new NbtList();
    }
}
