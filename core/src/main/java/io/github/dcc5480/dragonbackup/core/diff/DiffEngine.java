package io.github.dcc5480.dragonbackup.core.diff;

import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.nbt.NbtList;
import io.github.dcc5480.dragonbackup.core.nbt.UntypedInt;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Computes NBT diffs. It began as a port of the retired Python engine's compute_nbt_diff,
 * whose semantics ("Python ==", untyped values) the comments below still name.
 */
public final class DiffEngine {
    private DiffEngine() {
    }

    private static final String[][] FIXED_SIZE_LISTS = {
            {"pos", "3"}, {"motion", "3"}, {"rotation", "2"}, {"direction", "3"},
            {"equipment", "5"}, {"handitems", "2"}, {"armoritems", "4"}, {"tag.in", "9"},
    };

    static final double ARRAY_DIFF_DENSITY_THRESHOLD = 0.5;

    public static List<Op> diff(Object oldNbt, Object newNbt) {
        List<Op> ops = new ArrayList<>();
        compute(oldNbt, newNbt, "", ops);
        return ops;
    }

    // ------------------------------------------------------------------------------
    // Paths
    // ------------------------------------------------------------------------------

    /**
     * The empty key (Minecraft 26.1 wraps strings in mixed lists as {"": value}) is written
     * \\0; a backslash in a key is always escaped, so \\0 is never ambiguous.
     */
    static final String EMPTY_KEY_ESCAPE = "\\0";

    static String escapeKey(String key) {
        if (key.isEmpty()) {
            return EMPTY_KEY_ESCAPE;
        }
        if (key.indexOf('\\') < 0 && key.indexOf('.') < 0) {
            return key;
        }
        return key.replace("\\", "\\\\").replace(".", "\\.");
    }

    static String buildPath(String parent, String key) {
        String escaped = escapeKey(key);
        return parent.isEmpty() ? escaped : parent + "." + escaped;
    }

    /** Python untyped(): strip the tag type from a scalar whose type is unchanged. */
    static Object untyped(Object v) {
        if (v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long) {
            return new UntypedInt(((Number) v).longValue());
        }
        if (v instanceof Float) {
            return (double) (Float) v;
        }
        return v;
    }

    // ------------------------------------------------------------------------------
    // compute_nbt_diff
    // ------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    static void compute(Object oldNbt, Object newNbt, String path, List<Op> ops) {
        if (Nbt.pyType(oldNbt) != Nbt.pyType(newNbt)) {
            ops.add(new Op(path, Op.Kind.REPLACE, newNbt));
            return;
        }
        if (oldNbt instanceof Map) {
            diffCompound((Map<String, Object>) oldNbt, (Map<String, Object>) newNbt, path, ops);
        } else if (oldNbt instanceof List) {
            diffList((List<Object>) oldNbt, (List<Object>) newNbt, path, ops);
        } else if (oldNbt instanceof byte[] || oldNbt instanceof int[] || oldNbt instanceof long[]) {
            diffArray(oldNbt, newNbt, path, ops);
        } else if (!Nbt.exactEquals(oldNbt, newNbt)) {
            ops.add(new Op(path, Op.Kind.SET, untyped(newNbt)));
        }
    }

    private static boolean internal(String key) {
        return Level2.INTERNAL_KEYS.contains(key);
    }

    private static void diffCompound(Map<String, Object> oldMap, Map<String, Object> newMap, String path, List<Op> ops) {
        for (String key : oldMap.keySet()) {
            if (!newMap.containsKey(key) && !internal(key)) {
                ops.add(new Op(buildPath(path, key), Op.Kind.DELETE, null));
            }
        }
        for (Map.Entry<String, Object> e : newMap.entrySet()) {
            String key = e.getKey();
            if (!oldMap.containsKey(key) && !internal(key)) {
                ops.add(new Op(buildPath(path, key), Op.Kind.SET, e.getValue()));
            }
        }
        // apply keeps surviving keys in place and appends new ones; record the real order
        // if the new compound differs from that.
        List<String> predicted = new ArrayList<>();
        for (String key : oldMap.keySet()) {
            if (newMap.containsKey(key) && !internal(key)) {
                predicted.add(key);
            }
        }
        for (String key : newMap.keySet()) {
            if (!oldMap.containsKey(key) && !internal(key)) {
                predicted.add(key);
            }
        }
        List<String> actual = new ArrayList<>();
        for (String key : newMap.keySet()) {
            if (!internal(key)) {
                actual.add(key);
            }
        }
        if (!predicted.equals(actual)) {
            Map<String, Integer> position = new HashMap<>();
            for (int i = 0; i < predicted.size(); i++) {
                position.put(predicted.get(i), i);
            }
            long[] perm = new long[actual.size()];
            for (int i = 0; i < perm.length; i++) {
                perm[i] = position.get(actual.get(i));
            }
            ops.add(new Op(path, Op.Kind.ORDER, encodePermutation(perm)));
        }
        for (Map.Entry<String, Object> e : newMap.entrySet()) {
            String key = e.getKey();
            if (!oldMap.containsKey(key) || internal(key)) {
                continue;
            }
            String child = buildPath(path, key);
            if (key.equals(Level2.BLOCK_HASHES) || key.equals(Level2.BIOME_HASHES)) {
                Object oldArr = oldMap.get(key);
                Object newArr = e.getValue();
                if (oldArr instanceof long[] && newArr instanceof long[]) {
                    long[] a = (long[]) oldArr;
                    long[] b = (long[]) newArr;
                    String collisionKey = key.equals(Level2.BLOCK_HASHES) ? Level2.BLOCK_COLLISION : Level2.BIOME_COLLISION;
                    boolean collision = Level2.truthy(oldMap.get(collisionKey)) || Level2.truthy(newMap.get(collisionKey));
                    if (collision || crossPaletteCollision(oldMap, newMap, key)) {
                        if (!Arrays.equals(a, b)) {
                            ops.add(new Op(child, Op.Kind.REPLACE, b));
                        }
                        continue;
                    }
                    Op change = blockChanges(a, b, child);
                    if (change != null) {
                        ops.add(change);
                    } else if (!Arrays.equals(a, b)) {
                        ops.add(new Op(child, Op.Kind.REPLACE, b));
                    }
                    continue;
                }
            }
            compute(oldMap.get(key), e.getValue(), child, ops);
        }
    }

    /** Encodes a permutation as runs [start, length, ...] when shorter, else a plain list. */
    static Map<String, Object> encodePermutation(long[] perm) {
        List<Long> runs = new ArrayList<>();
        for (long index : perm) {
            int n = runs.size();
            if (n > 0 && runs.get(n - 2) + runs.get(n - 1) == index) {
                runs.set(n - 1, runs.get(n - 1) + 1);
            } else {
                runs.add(index);
                runs.add(1L);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (runs.size() < perm.length) {
            out.put("runs", runs);
        } else {
            List<Long> list = new ArrayList<>(perm.length);
            for (long p : perm) {
                list.add(p);
            }
            out.put("perm", list);
        }
        return out;
    }

    // ------------------------------------------------------------------------------
    // Block/biome hash arrays
    // ------------------------------------------------------------------------------

    static Op blockChanges(long[] a, long[] b, String path) {
        if (a.length != b.length) {
            return null;
        }
        int changed = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) {
                changed++;
            }
        }
        if (changed == 0 || changed > a.length * 0.5) {
            return null;
        }
        LinkedHashMap<Long, List<Long>> byHash = new LinkedHashMap<>();
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) {
                byHash.computeIfAbsent(b[i], k -> new ArrayList<>()).add((long) i);
            }
        }
        LinkedHashMap<String, Object> changes = new LinkedHashMap<>();
        for (Map.Entry<Long, List<Long>> e : byHash.entrySet()) {
            changes.put(Long.toString(e.getKey()), e.getValue());
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("changes", changes);
        return new Op(path, Op.Kind.BLOCK_CHANGES, value);
    }

    /** Same hash for different palette entries in the two sections (practically never). */
    @SuppressWarnings("unchecked")
    static boolean crossPaletteCollision(Map<String, Object> oldSection, Map<String, Object> newSection, String hashKey) {
        if (hashKey.equals(Level2.BLOCK_HASHES)) {
            Object op = Level2.blockPalette(oldSection);
            Object np = Level2.blockPalette(newSection);
            if (!Level2.truthy(op) || !Level2.truthy(np)) {
                return false;
            }
            Map<Long, Object> oldBy = new HashMap<>();
            for (Object entry : (List<Object>) op) {
                oldBy.put(Level2.hashBlockState(entry), entry);
            }
            Map<Long, Object> newBy = new HashMap<>();
            for (Object entry : (List<Object>) np) {
                newBy.put(Level2.hashBlockState(entry), entry);
            }
            for (Map.Entry<Long, Object> e : oldBy.entrySet()) {
                Object other = newBy.get(e.getKey());
                if (other != null && !looseEquals(e.getValue(), other)) {
                    return true;
                }
            }
            return false;
        }
        Object ob = oldSection.containsKey("biomes") ? oldSection.get("biomes") : new LinkedHashMap<>();
        Object nb = newSection.containsKey("biomes") ? newSection.get("biomes") : new LinkedHashMap<>();
        Object op = ob instanceof Map ? orEmpty(((Map<String, Object>) ob).get("palette")) : new NbtList();
        Object np = nb instanceof Map ? orEmpty(((Map<String, Object>) nb).get("palette")) : new NbtList();
        if (!Level2.truthy(op) || !Level2.truthy(np)) {
            return false;
        }
        Map<Long, Object> oldBy = new HashMap<>();
        for (Object biome : (List<Object>) op) {
            oldBy.put(Level2.hashBiome(biome), biome);
        }
        Map<Long, Object> newBy = new HashMap<>();
        for (Object biome : (List<Object>) np) {
            newBy.put(Level2.hashBiome(biome), biome);
        }
        for (Map.Entry<Long, Object> e : oldBy.entrySet()) {
            Object other = newBy.get(e.getKey());
            if (other != null && !looseEquals(e.getValue(), other)) {
                return true;
            }
        }
        return false;
    }

    private static Object orEmpty(Object v) {
        return v == null ? new NbtList() : v;
    }

    /** Python == on NBT values: order-insensitive dicts, numbers by value. */
    @SuppressWarnings("unchecked")
    static boolean looseEquals(Object a, Object b) {
        if (a instanceof Map && b instanceof Map) {
            Map<String, Object> ma = (Map<String, Object>) a;
            Map<String, Object> mb = (Map<String, Object>) b;
            if (!ma.keySet().equals(mb.keySet())) {
                return false;
            }
            for (Map.Entry<String, Object> e : ma.entrySet()) {
                if (!looseEquals(e.getValue(), mb.get(e.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof List && b instanceof List) {
            List<Object> la = (List<Object>) a;
            List<Object> lb = (List<Object>) b;
            if (la.size() != lb.size()) {
                return false;
            }
            for (int i = 0; i < la.size(); i++) {
                if (!looseEquals(la.get(i), lb.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (Nbt.isPyInt(a) && Nbt.isPyInt(b)) {
            return Level2.toLong(a) == Level2.toLong(b);
        }
        if ((a instanceof Number || a instanceof UntypedInt) && (b instanceof Number || b instanceof UntypedInt)) {
            return toDouble(a) == toDouble(b);
        }
        if (a instanceof byte[] && b instanceof byte[]) {
            return Arrays.equals((byte[]) a, (byte[]) b);
        }
        if (a instanceof int[] && b instanceof int[]) {
            return Arrays.equals((int[]) a, (int[]) b);
        }
        if (a instanceof long[] && b instanceof long[]) {
            return Arrays.equals((long[]) a, (long[]) b);
        }
        return Objects.equals(a, b);
    }

    private static double toDouble(Object v) {
        return v instanceof UntypedInt ? ((UntypedInt) v).value : ((Number) v).doubleValue();
    }

    // ------------------------------------------------------------------------------
    // Lists
    // ------------------------------------------------------------------------------

    private static void diffList(List<Object> oldList, List<Object> newList, String path, List<Op> ops) {
        if (isSectionsList(path, oldList) || isSectionsList(path, newList)) {
            diffSections(oldList, newList, path, ops);
            return;
        }
        if (fixedSizeListLength(path) >= 0) {
            diffFixedList(oldList, newList, path, ops);
            return;
        }
        if (isOrderedListOfLists(path)) {
            if (oldList.size() == newList.size()) {
                for (int i = 0; i < oldList.size(); i++) {
                    compute(oldList.get(i), newList.get(i), path + "[" + i + "]", ops);
                }
            } else {
                ops.add(new Op(path, Op.Kind.REPLACE, newList));
            }
            return;
        }
        int[] src = alignByIdentity(oldList, newList, ops, path);
        if (src != null) {
            for (int i = 0; i < src.length; i++) {
                String child = path + "[" + i + "]";
                if (src[i] < 0) {
                    ops.add(new Op(child, Op.Kind.SET, newList.get(i)));
                } else {
                    compute(oldList.get(src[i]), newList.get(i), child, ops);
                }
            }
            return;
        }
        if (!oldList.isEmpty() && !newList.isEmpty()) {
            diffPositional(oldList, newList, path, ops);
        } else if (oldList.isEmpty() && newList.isEmpty()) {
            int oldType = oldList instanceof NbtList ? ((NbtList) oldList).emptyType : 0;
            int newType = newList instanceof NbtList ? ((NbtList) newList).emptyType : 0;
            if (oldType != newType) {
                ops.add(new Op(path, Op.Kind.REPLACE, newList));
            }
        } else {
            ops.add(new Op(path, Op.Kind.REPLACE, newList));
        }
    }

    private static void diffPositional(List<Object> oldList, List<Object> newList, String path, List<Op> ops) {
        int min = Math.min(oldList.size(), newList.size());
        for (int i = 0; i < min; i++) {
            Object o = oldList.get(i);
            Object n = newList.get(i);
            if (o != n && !Nbt.exactEquals(o, n)) {
                String child = path + "[" + i + "]";
                if (o instanceof Map && n instanceof Map) {
                    compute(o, n, child, ops);
                } else if (Nbt.pyType(o) == Nbt.pyType(n)) {
                    ops.add(new Op(child, Op.Kind.SET, untyped(n)));
                } else {
                    ops.add(new Op(child, Op.Kind.REPLACE, n));
                }
            }
        }
        if (newList.size() > oldList.size()) {
            for (int i = oldList.size(); i < newList.size(); i++) {
                ops.add(new Op(path, Op.Kind.INSERT, newList.get(i)));
            }
        } else if (oldList.size() > newList.size()) {
            ops.add(new Op(path, Op.Kind.TRUNCATE, (long) newList.size()));
        }
    }

    static boolean isSectionsList(String path, List<Object> items) {
        if (items.isEmpty()) {
            return false;
        }
        if (!path.contains("Sections") && !path.contains("sections")) {
            return false;
        }
        Object first = items.get(0);
        return first instanceof Map && (((Map<?, ?>) first).containsKey("Y") || ((Map<?, ?>) first).containsKey("y"));
    }

    static int fixedSizeListLength(String path) {
        if (path.isEmpty()) {
            return -1;
        }
        String clean = path.toLowerCase(java.util.Locale.ROOT);
        while (clean.indexOf('[') >= 0) {
            int start = clean.indexOf('[');
            int end = clean.indexOf(']', start);
            if (end == -1) {
                break;
            }
            clean = clean.substring(0, start) + clean.substring(end + 1);
        }
        for (String[] entry : FIXED_SIZE_LISTS) {
            if (clean.equals(entry[0]) || clean.endsWith("." + entry[0])) {
                return Integer.parseInt(entry[1]);
            }
        }
        return -1;
    }

    private static void diffFixedList(List<Object> oldList, List<Object> newList, String path, List<Op> ops) {
        if (oldList.size() != newList.size()) {
            ops.add(new Op(path, Op.Kind.REPLACE, newList));
            return;
        }
        for (int i = 0; i < oldList.size(); i++) {
            Object o = oldList.get(i);
            Object n = newList.get(i);
            if (!Nbt.exactEquals(o, n)) {
                Object value = Nbt.pyType(o) == Nbt.pyType(n) ? untyped(n) : n;
                ops.add(new Op(path + "[" + i + "]", Op.Kind.SET, value));
            }
        }
    }

    static boolean isOrderedListOfLists(String path) {
        if (path.isEmpty()) {
            return false;
        }
        int dot = path.lastIndexOf('.');
        String last = (dot >= 0 ? path.substring(dot + 1) : path).toLowerCase(java.util.Locale.ROOT);
        int bracket = last.indexOf('[');
        if (bracket >= 0) {
            last = last.substring(0, bracket);
        }
        return last.equals("postprocessing") || last.equals("post_processing");
    }

    // ------------------------------------------------------------------------------
    // Identity alignment
    // ------------------------------------------------------------------------------

    /** Identity of a list item (UUID, UUIDMost/Least, x/y/z or Slot), or null. */
    static String itemIdentity(Object item) {
        if (!(item instanceof Map)) {
            return null;
        }
        Map<?, ?> m = (Map<?, ?>) item;
        Object uuid = m.get("UUID");
        if (uuid instanceof int[]) {
            return "uuid:" + Arrays.toString((int[]) uuid);
        }
        Object most = m.get("UUIDMost");
        Object least = m.get("UUIDLeast");
        if (Nbt.isPyInt(most) && Nbt.isPyInt(least)) {
            return "uuid:" + Level2.toLong(most) + "," + Level2.toLong(least);
        }
        Object x = m.get("x");
        Object y = m.get("y");
        Object z = m.get("z");
        if (Nbt.isPyInt(x) && Nbt.isPyInt(y) && Nbt.isPyInt(z) && !(x instanceof Boolean)) {
            return "pos:" + Level2.toLong(x) + "," + Level2.toLong(y) + "," + Level2.toLong(z);
        }
        Object slot = m.get("Slot");
        if (Nbt.isPyInt(slot)) {
            return "slot:" + Level2.toLong(slot);
        }
        return null;
    }

    /** Emits the ALIGN op and returns the source index of each new item, or null. */
    private static int[] alignByIdentity(List<Object> oldList, List<Object> newList, List<Op> ops, String path) {
        if (oldList.isEmpty() || newList.isEmpty() || !(oldList.get(0) instanceof Map)) {
            return null;
        }
        List<String> oldIds = new ArrayList<>(oldList.size());
        Set<String> seen = new HashSet<>();
        for (Object item : oldList) {
            String id = itemIdentity(item);
            if (id == null || !seen.add(id)) {
                return null;
            }
            oldIds.add(id);
        }
        List<String> newIds = new ArrayList<>(newList.size());
        seen.clear();
        for (Object item : newList) {
            String id = itemIdentity(item);
            if (id == null || !seen.add(id)) {
                return null;
            }
            newIds.add(id);
        }
        Set<String> kinds = new HashSet<>();
        for (String id : oldIds) {
            kinds.add(id.substring(0, id.indexOf(':')));
        }
        for (String id : newIds) {
            kinds.add(id.substring(0, id.indexOf(':')));
        }
        if (kinds.size() != 1) {
            return null;
        }
        Map<String, Integer> position = new HashMap<>();
        for (int i = 0; i < oldIds.size(); i++) {
            position.put(oldIds.get(i), i);
        }
        int[] src = new int[newIds.size()];
        boolean identity = oldList.size() == newList.size();
        for (int i = 0; i < src.length; i++) {
            Integer p = position.get(newIds.get(i));
            src[i] = p == null ? -1 : p;
            if (src[i] != i) {
                identity = false;
            }
        }
        if (identity) {
            return null;
        }
        List<Long> runs = new ArrayList<>();
        for (int index : src) {
            int n = runs.size();
            if (n > 0) {
                long start = runs.get(n - 2);
                long len = runs.get(n - 1);
                if ((index < 0 && start < 0) || (index >= 0 && start >= 0 && start + len == index)) {
                    runs.set(n - 1, len + 1);
                    continue;
                }
            }
            runs.add((long) index);
            runs.add(1L);
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("runs", runs);
        ops.add(new Op(path, Op.Kind.ALIGN, value));
        return src;
    }

    // ------------------------------------------------------------------------------
    // Sections (matched by Y)
    // ------------------------------------------------------------------------------

    /** Hashable Y key (numbers by value, as Python dict keys). */
    private static Object yKey(Map<?, ?> section) {
        Object y = section.containsKey("Y") ? section.get("Y") : section.get("y");
        if (Nbt.isPyInt(y)) {
            return Level2.toLong(y);
        }
        return y == null ? "None" : y;
    }

    private static String yText(Map<?, ?> section) {
        Object y = section.containsKey("Y") ? section.get("Y") : section.get("y");
        if (y == null) {
            return "None";
        }
        if (Nbt.isPyInt(y)) {
            return Long.toString(Level2.toLong(y));
        }
        if (y instanceof Float || y instanceof Double) {
            return PyRepr.floatRepr(((Number) y).doubleValue());
        }
        return y.toString();
    }

    private static void diffSections(List<Object> oldSections, List<Object> newSections, String path, List<Op> ops) {
        Map<Object, Map<?, ?>> oldByY = new HashMap<>();
        Map<Object, Map<?, ?>> newByY = new HashMap<>();
        List<Object> oldOrder = new ArrayList<>();
        List<Object> newOrder = new ArrayList<>();
        Map<Object, String> yTexts = new HashMap<>();
        for (Object s : oldSections) {
            Map<?, ?> section = Level2.asMap(s);
            Object y = yKey(section);
            oldByY.put(y, section);
            oldOrder.add(y);
            yTexts.put(y, yText(section));
        }
        for (Object s : newSections) {
            Map<?, ?> section = Level2.asMap(s);
            Object y = yKey(section);
            newByY.put(y, section);
            newOrder.add(y);
            yTexts.put(y, yText(section));
        }
        if (new HashSet<>(oldOrder).size() != oldOrder.size() || new HashSet<>(newOrder).size() != newOrder.size()) {
            ops.add(new Op(path, Op.Kind.REPLACE, newSections));
            return;
        }
        for (Object y : oldOrder) {
            if (!newByY.containsKey(y)) {
                ops.add(new Op(path + "[Y=" + yTexts.get(y) + "]", Op.Kind.DELETE, null));
            }
        }
        for (Object y : newOrder) {
            if (!oldByY.containsKey(y)) {
                ops.add(new Op(path + "[Y=" + yTexts.get(y) + "]", Op.Kind.SET, newByY.get(y)));
            }
        }
        for (Object y : newOrder) {
            if (oldByY.containsKey(y)) {
                compute(oldByY.get(y), newByY.get(y), path + "[Y=" + yTexts.get(y) + "]", ops);
            }
        }
        List<Object> predicted = new ArrayList<>();
        for (Object y : oldOrder) {
            if (newByY.containsKey(y)) {
                predicted.add(y);
            }
        }
        for (Object y : newOrder) {
            if (!oldByY.containsKey(y)) {
                int insertPos = predicted.size();
                for (int i = 0; i < predicted.size(); i++) {
                    if (compareY(predicted.get(i), y) > 0) {
                        insertPos = i;
                        break;
                    }
                }
                predicted.add(insertPos, y);
            }
        }
        if (!predicted.equals(newOrder)) {
            List<Long> ys = new ArrayList<>();
            for (Object y : newOrder) {
                if (!(y instanceof Long)) {
                    throw new IllegalStateException("Section Y is not an integer");
                }
                ys.add((Long) y);
            }
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("ys", ys);
            ops.add(new Op(path, Op.Kind.ORDER, value));
        }
    }

    private static int compareY(Object existing, Object y) {
        if (existing instanceof Long && y instanceof Long) {
            return Long.compare((Long) existing, (Long) y);
        }
        if ("None".equals(existing)) {
            return -1;
        }
        throw new IllegalStateException("Cannot compare section Y values");
    }

    // ------------------------------------------------------------------------------
    // Arrays
    // ------------------------------------------------------------------------------

    private static void diffArray(Object oldArr, Object newArr, String path, List<Op> ops) {
        int n;
        int changed = 0;
        String type;
        if (oldArr instanceof byte[]) {
            byte[] a = (byte[]) oldArr;
            byte[] b = (byte[]) newArr;
            if (Arrays.equals(a, b)) {
                return;
            }
            if (a.length != b.length) {
                ops.add(new Op(path, Op.Kind.REPLACE, newArr));
                return;
            }
            n = a.length;
            for (int i = 0; i < n; i++) {
                if (a[i] != b[i]) {
                    changed++;
                }
            }
            type = "ByteArray";
        } else if (oldArr instanceof int[]) {
            int[] a = (int[]) oldArr;
            int[] b = (int[]) newArr;
            if (Arrays.equals(a, b)) {
                return;
            }
            if (a.length != b.length) {
                ops.add(new Op(path, Op.Kind.REPLACE, newArr));
                return;
            }
            n = a.length;
            for (int i = 0; i < n; i++) {
                if (a[i] != b[i]) {
                    changed++;
                }
            }
            type = "IntArray";
        } else {
            long[] a = (long[]) oldArr;
            long[] b = (long[]) newArr;
            if (Arrays.equals(a, b)) {
                return;
            }
            if (a.length != b.length) {
                ops.add(new Op(path, Op.Kind.REPLACE, newArr));
                return;
            }
            n = a.length;
            for (int i = 0; i < n; i++) {
                if (a[i] != b[i]) {
                    changed++;
                }
            }
            type = "LongArray";
        }
        if ((double) changed / n > ARRAY_DIFF_DENSITY_THRESHOLD) {
            ops.add(new Op(path, Op.Kind.REPLACE, newArr));
            return;
        }
        long patchSize = (long) changed * 6;
        long replaceSize = oldArr instanceof byte[] ? n / 3 : (long) n * 2;
        if (patchSize >= replaceSize) {
            ops.add(new Op(path, Op.Kind.REPLACE, newArr));
            return;
        }
        List<Object> patches = new ArrayList<>(changed);
        for (int i = 0; i < n; i++) {
            long before;
            long after;
            if (oldArr instanceof byte[]) {
                before = ((byte[]) oldArr)[i];
                after = ((byte[]) newArr)[i];
            } else if (oldArr instanceof int[]) {
                before = ((int[]) oldArr)[i];
                after = ((int[]) newArr)[i];
            } else {
                before = ((long[]) oldArr)[i];
                after = ((long[]) newArr)[i];
            }
            if (before != after) {
                List<Long> pair = new ArrayList<>(2);
                pair.add((long) i);
                pair.add(after);
                patches.add(pair);
            }
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("type", type);
        value.put("patches", patches);
        ops.add(new Op(path, Op.Kind.ARRAY_PATCH, value));
    }
}
