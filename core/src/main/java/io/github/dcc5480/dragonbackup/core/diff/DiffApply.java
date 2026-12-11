package io.github.dcc5480.dragonbackup.core.diff;

import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.nbt.NbtList;
import io.github.dcc5480.dragonbackup.core.nbt.UntypedInt;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Applies diff operations to parsed NBT in place. It keeps the semantics of the retired
 * Python engine's apply_nbt_diff, including its path syntax quirks, so stored diffs
 * written by either implementation restore identically.
 */
public final class DiffApply {
    private DiffApply() {
    }

    public static class ApplyException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public ApplyException(String message) {
            super(message);
        }
    }

    // ------------------------------------------------------------------------------
    // Path parsing
    // ------------------------------------------------------------------------------

    /** Section addressed by Y. */
    static final class YPart {
        final long y;

        YPart(long y) {
            this.y = y;
        }
    }

    /** Item addressed by identity, or a compound key written as [a,b] ("coords"). */
    static final class IdPart {
        final String type;
        final Object value;

        IdPart(String type, Object value) {
            this.type = type;
            this.value = value;
        }
    }

    static List<Object> parsePath(String path) {
        List<Object> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean emptyKey = false; // \0: the current part is the empty key
        int i = 0;
        int n = path.length();
        while (i < n) {
            char c = path.charAt(i);
            if (c == '\\' && i + 1 < n) {
                char next = path.charAt(i + 1);
                if (next == '0' && current.length() == 0) {
                    emptyKey = true;
                    i += 2;
                    continue;
                }
                if (next == '.') {
                    current.append('.');
                    i += 2;
                    continue;
                } else if (next == '\\') {
                    current.append('\\');
                    i += 2;
                    continue;
                }
                current.append(c);
            } else if (c == '.') {
                if (current.length() > 0 || emptyKey) {
                    parts.add(current.toString());
                    current.setLength(0);
                    emptyKey = false;
                }
            } else if (c == '[') {
                if (current.length() > 0 || emptyKey) {
                    parts.add(current.toString());
                    current.setLength(0);
                    emptyKey = false;
                }
                int j = i + 1;
                while (j < n && path.charAt(j) != ']') {
                    j++;
                }
                String content = path.substring(i + 1, j);
                int eq = content.indexOf('=');
                if (eq >= 0) {
                    String idType = content.substring(0, eq);
                    String idVal = content.substring(eq + 1);
                    if (idType.equals("Y")) {
                        parts.add(new YPart(pyInt(idVal)));
                    } else if (idType.equals("uuid") || idType.equals("slot")) {
                        parts.add(new IdPart(idType, idVal));
                    } else if (idType.equals("uuid_pair")) {
                        String[] vals = idVal.split(",", -1);
                        parts.add(new IdPart(idType, new long[]{pyInt(vals[0]), pyInt(vals[1])}));
                    } else if (idType.equals("xyz")) {
                        String[] vals = idVal.split(",", -1);
                        parts.add(new IdPart(idType, new long[]{pyInt(vals[0]), pyInt(vals[1]), pyInt(vals[2])}));
                    } else {
                        parts.add(new IdPart(idType, idVal));
                    }
                } else if (content.indexOf(',') >= 0) {
                    parts.add(new IdPart("coords", "[" + content + "]"));
                } else {
                    parts.add((int) pyInt(content));
                }
                i = j;
            } else {
                current.append(c);
            }
            i++;
        }
        if (current.length() > 0 || emptyKey) {
            parts.add(current.toString());
        }
        return parts;
    }

    /** Python int(str): optional whitespace and sign, digits with single underscores. */
    static long pyInt(String s) {
        String t = s.trim();
        if (t.isEmpty()) {
            throw new ApplyException("invalid literal for int(): '" + s + "'");
        }
        int start = 0;
        boolean neg = false;
        if (t.charAt(0) == '+' || t.charAt(0) == '-') {
            neg = t.charAt(0) == '-';
            start = 1;
        }
        StringBuilder digits = new StringBuilder();
        boolean lastUnderscore = true;
        for (int i = start; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '_') {
                if (lastUnderscore) {
                    throw new ApplyException("invalid literal for int(): '" + s + "'");
                }
                lastUnderscore = true;
            } else if (Character.isDigit(c)) {
                digits.append(Character.digit(c, 10));
                lastUnderscore = false;
            } else {
                throw new ApplyException("invalid literal for int(): '" + s + "'");
            }
        }
        if (digits.length() == 0 || lastUnderscore) {
            throw new ApplyException("invalid literal for int(): '" + s + "'");
        }
        long v = Long.parseLong(digits.toString());
        return neg ? -v : v;
    }

    // ------------------------------------------------------------------------------
    // Applying
    // ------------------------------------------------------------------------------

    public static Map<String, Object> apply(Map<String, Object> base, List<Op> ops) {
        for (Op op : ops) {
            if (op.path == null || op.path.isEmpty()) {
                if (op.kind == Op.Kind.ORDER) {
                    applyOrder(base, op.value);
                }
                continue;
            }
            applyOp(base, op);
        }
        return base;
    }

    private static Object sectionY(Map<?, ?> section) {
        return section.containsKey("Y") ? section.get("Y") : section.get("y");
    }

    private static boolean yEquals(Object sectionY, long y) {
        if (Nbt.isPyInt(sectionY)) {
            return Level2.toLong(sectionY) == y;
        }
        if (sectionY instanceof Float || sectionY instanceof Double) {
            return ((Number) sectionY).doubleValue() == y;
        }
        return false;
    }

    private static boolean yGreater(Object sectionY, long y) {
        if (sectionY == null) {
            return false;
        }
        if (Nbt.isPyInt(sectionY)) {
            return Level2.toLong(sectionY) > y;
        }
        if (sectionY instanceof Float || sectionY instanceof Double) {
            return ((Number) sectionY).doubleValue() > y;
        }
        throw new ApplyException("Cannot compare section Y");
    }

    @SuppressWarnings("unchecked")
    private static int findSectionByY(List<Object> sections, long y) {
        for (int i = 0; i < sections.size(); i++) {
            Map<String, Object> s = Level2.asMap(sections.get(i));
            if (yEquals(sectionY(s), y)) {
                return i;
            }
        }
        return -1;
    }

    private static int sortedInsertPos(List<Object> sections, long y) {
        for (int i = 0; i < sections.size(); i++) {
            if (yGreater(sectionY(Level2.asMap(sections.get(i))), y)) {
                return i;
            }
        }
        return sections.size();
    }

    @SuppressWarnings("unchecked")
    private static int findItemByIdentity(List<Object> items, IdPart id) {
        for (int i = 0; i < items.size(); i++) {
            if (!(items.get(i) instanceof Map)) {
                continue;
            }
            Map<String, Object> item = (Map<String, Object>) items.get(i);
            switch (id.type) {
                case "uuid": {
                    Object v = getCi(item, "UUID", "uuid");
                    if (v != null && Level2.pyStr(v).equals(id.value)) {
                        return i;
                    }
                    break;
                }
                case "uuid_pair": {
                    Object least = getCi(item, "UUIDLeast", "uuid_least");
                    Object most = getCi(item, "UUIDMost", "uuid_most");
                    long[] want = (long[]) id.value;
                    if (Nbt.isPyInt(least) && Nbt.isPyInt(most) && Level2.toLong(least) == want[0] && Level2.toLong(most) == want[1]) {
                        return i;
                    }
                    break;
                }
                case "slot": {
                    Object v = getCi(item, "Slot", "slot");
                    if (v != null && Level2.pyStr(v).equals(id.value)) {
                        return i;
                    }
                    break;
                }
                case "xyz": {
                    Object x = getCi(item, "x");
                    Object y = getCi(item, "y");
                    Object z = getCi(item, "z");
                    long[] want = (long[]) id.value;
                    if (Nbt.isPyInt(x) && Nbt.isPyInt(y) && Nbt.isPyInt(z) && Level2.toLong(x) == want[0]
                            && Level2.toLong(y) == want[1] && Level2.toLong(z) == want[2]) {
                        return i;
                    }
                    break;
                }
                default:
                    break;
            }
        }
        return -1;
    }

    private static final String[][] KEY_ALIASES = {
            {"UUID", "uuid"}, {"UUIDLeast", "uuid_least"}, {"UUIDMost", "uuid_most"}, {"Slot", "slot"},
            {"Sections", "sections"}, {"BlockStates", "block_states"}, {"PostProcessing", "post_processing"},
            {"TileEntities", "block_entities"}, {"Entities", "entities"},
    };

    /** The value of the first of keys the compound has, as written, in lowercase or by an alias (KEY_ALIASES); else null. */
    private static Object getCi(Map<String, Object> d, String... keys) {
        for (String key : keys) {
            if (d.containsKey(key)) {
                return d.get(key);
            }
            String lower = key.toLowerCase(java.util.Locale.ROOT);
            if (d.containsKey(lower)) {
                return d.get(lower);
            }
            for (String[] alias : KEY_ALIASES) {
                if (alias[0].equals(key) && d.containsKey(alias[1])) {
                    return d.get(alias[1]);
                }
            }
            for (String[] alias : KEY_ALIASES) {
                if (lower.equals(alias[1].toLowerCase(java.util.Locale.ROOT)) && d.containsKey(alias[0])) {
                    return d.get(alias[0]);
                }
            }
        }
        return null;
    }

    private static int listIndex(List<?> list, int idx) {
        int i = idx < 0 ? idx + list.size() : idx;
        if (i < 0 || i >= list.size()) {
            throw new ApplyException("list index out of range");
        }
        return i;
    }

    @SuppressWarnings("unchecked")
    private static Object child(Object current, Object key) {
        if (key instanceof Integer) {
            if (!(current instanceof List)) {
                throw new ApplyException("Integer index into a non-list");
            }
            List<Object> l = (List<Object>) current;
            return l.get(listIndex(l, (Integer) key));
        }
        if (!(current instanceof Map)) {
            throw new ApplyException("Key lookup in a non-compound");
        }
        Map<String, Object> m = (Map<String, Object>) current;
        if (!m.containsKey(key)) {
            throw new ApplyException("Missing key " + key);
        }
        return m.get(key);
    }

    /** Coerce an untyped diff value to the tag type of the value it replaces. */
    static Object coerceLike(Object existing, Object value) {
        if (value instanceof UntypedInt || value instanceof Double) {
            double d = value instanceof UntypedInt ? ((UntypedInt) value).value : (Double) value;
            long l = value instanceof UntypedInt ? ((UntypedInt) value).value : (long) (double) (Double) value;
            if (existing instanceof Byte) {
                return (byte) checkedInt(value, l, -128, 127);
            }
            if (existing instanceof Short) {
                return (short) checkedInt(value, l, -32768, 32767);
            }
            if (existing instanceof Integer) {
                return (int) checkedInt(value, l, Integer.MIN_VALUE, Integer.MAX_VALUE);
            }
            if (existing instanceof Long) {
                return checkedInt(value, l, Long.MIN_VALUE, Long.MAX_VALUE);
            }
            if (existing instanceof Float) {
                return (float) d;
            }
        }
        return value;
    }

    private static long checkedInt(Object value, long l, long min, long max) {
        if (value instanceof Double) {
            double d = (Double) value;
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new ApplyException("Cannot convert float to integer");
            }
        }
        if (l < min || l > max) {
            // Fails here; the Python engine kept the value and failed when writing it.
            throw new ApplyException("Value out of range for tag type");
        }
        return l;
    }

    @SuppressWarnings("unchecked")
    static void applyOp(Map<String, Object> nbt, Op op) {
        List<Object> parts = parsePath(op.path);
        if (parts.isEmpty()) {
            return;
        }
        Object current = nbt;
        for (int i = 0; i < parts.size() - 1; i++) {
            Object part = parts.get(i);
            if (part instanceof YPart) {
                List<Object> sections = asList(current);
                long y = ((YPart) part).y;
                int idx = findSectionByY(sections, y);
                if (idx < 0) {
                    LinkedHashMap<String, Object> placeholder = new LinkedHashMap<>();
                    placeholder.put("Y", new UntypedInt(y));
                    sections.add(sortedInsertPos(sections, y), placeholder);
                    current = placeholder;
                } else {
                    current = sections.get(idx);
                }
            } else if (part instanceof IdPart) {
                IdPart id = (IdPart) part;
                if (id.type.equals("coords")) {
                    current = child(current, id.value);
                } else {
                    List<Object> items = asList(current);
                    int idx = findItemByIdentity(items, id);
                    if (idx < 0) {
                        return;
                    }
                    current = items.get(idx);
                }
            } else {
                current = child(current, part);
            }
        }
        Object last = parts.get(parts.size() - 1);
        switch (op.kind) {
            case SET:
            case REPLACE:
                applySet(current, last, op);
                break;
            case ALIGN: {
                Object target;
                if (last instanceof IdPart && ((IdPart) last).type.equals("coords")) {
                    target = child(current, ((IdPart) last).value);
                } else if (last instanceof YPart) {
                    List<Object> sections = asList(current);
                    int idx = findSectionByY(sections, ((YPart) last).y);
                    target = idx < 0 ? null : sections.get(idx);
                } else if (last instanceof IdPart) {
                    throw new ApplyException("ALIGN on an identity path");
                } else {
                    target = child(current, last);
                }
                if (target instanceof List) {
                    applyAlign((List<Object>) target, op.value);
                }
                break;
            }
            case ORDER: {
                Object target;
                if (last instanceof YPart) {
                    List<Object> sections = asList(current);
                    int idx = findSectionByY(sections, ((YPart) last).y);
                    target = idx < 0 ? null : sections.get(idx);
                } else if (last instanceof IdPart) {
                    IdPart id = (IdPart) last;
                    if (id.type.equals("coords")) {
                        target = child(current, id.value);
                    } else {
                        List<Object> items = asList(current);
                        int idx = findItemByIdentity(items, id);
                        target = idx < 0 ? null : items.get(idx);
                    }
                } else {
                    target = child(current, last);
                }
                if (target != null) {
                    applyOrder(target, op.value);
                }
                break;
            }
            case DELETE:
                applyDelete(current, last);
                break;
            case INSERT: {
                Object target = last instanceof Integer || last instanceof String ? child(current, last) : current;
                if (target instanceof List) {
                    ((List<Object>) target).add(op.value);
                }
                break;
            }
            case REMOVE: {
                Object target = last instanceof Integer || last instanceof String ? child(current, last) : current;
                if (target instanceof List) {
                    List<Object> list = (List<Object>) target;
                    for (int i = 0; i < list.size(); i++) {
                        if (DiffEngine.looseEquals(list.get(i), op.value)) {
                            list.remove(i);
                            break;
                        }
                    }
                }
                break;
            }
            case TRUNCATE: {
                Object target = last instanceof Integer || last instanceof String ? child(current, last) : current;
                long length = Level2.toLong(op.value);
                if (target instanceof List) {
                    List<Object> list = (List<Object>) target;
                    if (list.size() > length) {
                        long start = length < 0 ? Math.max(0, list.size() + length) : length;
                        list.subList((int) start, list.size()).clear();
                    }
                }
                break;
            }
            case ARRAY_PATCH:
                applyArrayPatch(current, last, (Map<String, Object>) op.value);
                break;
            case BLOCK_CHANGES:
                applyBlockChanges(current, last, (Map<String, Object>) op.value);
                break;
            default:
                throw new ApplyException("Unsupported operation " + op.kind);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        if (!(o instanceof List)) {
            throw new ApplyException("Expected a list");
        }
        return (List<Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static void applySet(Object current, Object last, Op op) {
        Object value = op.value;
        if (last instanceof YPart) {
            List<Object> sections = asList(current);
            long y = ((YPart) last).y;
            int idx = findSectionByY(sections, y);
            if (idx >= 0) {
                sections.set(idx, value);
            } else {
                sections.add(sortedInsertPos(sections, y), value);
            }
        } else if (last instanceof IdPart) {
            IdPart id = (IdPart) last;
            if (id.type.equals("coords")) {
                if (!(current instanceof Map)) {
                    throw new ApplyException("Key assignment in a non-compound");
                }
                ((Map<String, Object>) current).put((String) id.value, value);
            } else {
                List<Object> items = asList(current);
                int idx = findItemByIdentity(items, id);
                if (idx >= 0) {
                    items.set(idx, value);
                } else {
                    items.add(value);
                }
            }
        } else if (last instanceof Integer) {
            List<Object> list = asList(current);
            int idx = (Integer) last;
            if (op.kind == Op.Kind.SET && idx < list.size()) {
                value = coerceLike(list.get(listIndex(list, idx)), value);
            }
            list.set(listIndex(list, idx), value);
        } else {
            if (!(current instanceof Map)) {
                throw new ApplyException("Key assignment in a non-compound");
            }
            Map<String, Object> m = (Map<String, Object>) current;
            String key = (String) last;
            if (op.kind == Op.Kind.SET && m.containsKey(key)) {
                value = coerceLike(m.get(key), value);
            }
            m.put(key, value);
        }
    }

    @SuppressWarnings("unchecked")
    private static void applyDelete(Object current, Object last) {
        if (last instanceof YPart) {
            List<Object> sections = asList(current);
            int idx = findSectionByY(sections, ((YPart) last).y);
            if (idx >= 0) {
                sections.remove(idx);
            }
        } else if (last instanceof IdPart) {
            IdPart id = (IdPart) last;
            if (id.type.equals("coords")) {
                if (!(current instanceof Map) || !((Map<String, Object>) current).containsKey(id.value)) {
                    throw new ApplyException("Missing key " + id.value);
                }
                ((Map<String, Object>) current).remove(id.value);
            } else {
                List<Object> items = asList(current);
                int idx = findItemByIdentity(items, id);
                if (idx >= 0) {
                    items.remove(idx);
                }
            }
        } else if (last instanceof Integer) {
            List<Object> list = asList(current);
            list.remove(listIndex(list, (Integer) last));
        } else {
            if (!(current instanceof Map) || !((Map<String, Object>) current).containsKey(last)) {
                throw new ApplyException("Missing key " + last);
            }
            ((Map<String, Object>) current).remove(last);
        }
    }

    @SuppressWarnings("unchecked")
    static void applyAlign(List<Object> target, Object valueObj) {
        Map<String, Object> value = (Map<String, Object>) valueObj;
        List<Object> runs = (List<Object>) value.get("runs");
        List<Object> rebuilt = new ArrayList<>();
        for (int i = 0; i + 1 < runs.size(); i += 2) {
            long start = Level2.toLong(runs.get(i));
            long length = Level2.toLong(runs.get(i + 1));
            if (start < 0) {
                for (long k = 0; k < length; k++) {
                    rebuilt.add(new LinkedHashMap<String, Object>());
                }
            } else {
                // Python slice semantics: clamp to the list bounds.
                long from = Math.min(start, target.size());
                long to = Math.min(start + Math.max(0, length), target.size());
                for (long k = from; k < to; k++) {
                    rebuilt.add(target.get((int) k));
                }
            }
        }
        target.clear();
        target.addAll(rebuilt);
    }

    @SuppressWarnings("unchecked")
    static void applyOrder(Object target, Object valueObj) {
        Map<String, Object> value = (Map<String, Object>) valueObj;
        if (target instanceof Map && (value.containsKey("perm") || value.containsKey("runs"))) {
            Map<String, Object> map = (Map<String, Object>) target;
            List<String> current = new ArrayList<>();
            for (String k : map.keySet()) {
                if (!Level2.INTERNAL_KEYS.contains(k)) {
                    current.add(k);
                }
            }
            List<Long> perm = decodePermutation(value);
            if (perm.size() != current.size()) {
                return;
            }
            List<Object> keys = new ArrayList<>();
            for (Long p : perm) {
                keys.add(current.get((int) (long) p));
            }
            reorderKeys(map, keys);
        } else if (target instanceof Map && value.containsKey("keys")) {
            reorderKeys((Map<String, Object>) target, (List<Object>) value.get("keys"));
        } else if (target instanceof List && value.containsKey("ys")) {
            List<Object> sections = (List<Object>) target;
            LinkedHashMap<Object, Object> byY = new LinkedHashMap<>();
            for (Object s : sections) {
                Object y = sectionY(Level2.asMap(s));
                Object key = Nbt.isPyInt(y) ? (Object) Level2.toLong(y) : y;
                if (!byY.containsKey(key)) {
                    byY.put(key, s);
                }
            }
            List<Object> ordered = new ArrayList<>();
            for (Object y : (List<Object>) value.get("ys")) {
                Object key = Nbt.isPyInt(y) ? (Object) Level2.toLong(y) : y;
                if (byY.containsKey(key)) {
                    ordered.add(byY.remove(key));
                }
            }
            Set<Object> leftover = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            leftover.addAll(byY.values());
            for (Object s : sections) {
                if (leftover.contains(s)) {
                    ordered.add(s);
                }
            }
            sections.clear();
            sections.addAll(ordered);
        }
    }

    private static void reorderKeys(Map<String, Object> map, List<Object> order) {
        LinkedHashMap<String, Object> items = new LinkedHashMap<>();
        Set<Object> listed = new HashSet<>(order);
        for (Object k : order) {
            if (map.containsKey(k) && !items.containsKey(k)) {
                items.put((String) k, map.get(k));
            }
        }
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!listed.contains(e.getKey())) {
                items.put(e.getKey(), e.getValue());
            }
        }
        map.clear();
        map.putAll(items);
    }

    @SuppressWarnings("unchecked")
    static List<Long> decodePermutation(Map<String, Object> value) {
        List<Long> out = new ArrayList<>();
        if (value.containsKey("perm")) {
            for (Object p : (List<Object>) value.get("perm")) {
                out.add(Level2.toLong(p));
            }
            return out;
        }
        List<Object> runs = (List<Object>) value.get("runs");
        for (int i = 0; i + 1 < runs.size(); i += 2) {
            long start = Level2.toLong(runs.get(i));
            long length = Level2.toLong(runs.get(i + 1));
            for (long k = 0; k < length; k++) {
                out.add(start + k);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void applyArrayPatch(Object current, Object last, Map<String, Object> value) {
        String type = value.containsKey("type") ? String.valueOf(value.get("type")) : "IntArray";
        List<Object> patches = value.containsKey("patches") ? (List<Object>) value.get("patches") : new ArrayList<>();
        Object old = child(current, last);
        long[] data = Level2.longData(old instanceof NbtList ? old : old);
        for (Object p : patches) {
            List<Object> pair = (List<Object>) p;
            long idx = Level2.toLong(pair.get(0));
            long v = Level2.toLong(pair.get(1));
            if (idx < data.length) {
                int i = (int) (idx < 0 ? idx + data.length : idx);
                if (i < 0) {
                    throw new ApplyException("list index out of range");
                }
                data[i] = v;
            }
        }
        Object result;
        if (type.equals("IntArray")) {
            int[] out = new int[data.length];
            for (int i = 0; i < out.length; i++) {
                if (data[i] < Integer.MIN_VALUE || data[i] > Integer.MAX_VALUE) {
                    throw new ApplyException("IntArray value out of range");
                }
                out[i] = (int) data[i];
            }
            result = out;
        } else if (type.equals("LongArray")) {
            result = data;
        } else if (type.equals("ByteArray")) {
            byte[] out = new byte[data.length];
            for (int i = 0; i < out.length; i++) {
                out[i] = (byte) data[i];
            }
            result = out;
        } else {
            throw new ApplyException("Unknown array type " + type);
        }
        assign(current, last, result);
    }

    @SuppressWarnings("unchecked")
    private static void applyBlockChanges(Object current, Object last, Map<String, Object> value) {
        Map<String, Object> changes = value.containsKey("changes") ? (Map<String, Object>) value.get("changes") : new LinkedHashMap<>();
        long[] data = Level2.longData(child(current, last)).clone();
        for (Map.Entry<String, Object> e : changes.entrySet()) {
            long hash = pyInt(e.getKey());
            for (Object idx : (List<Object>) e.getValue()) {
                long i = Level2.toLong(idx);
                if (i < data.length) {
                    int k = (int) (i < 0 ? i + data.length : i);
                    if (k < 0) {
                        throw new ApplyException("list index out of range");
                    }
                    data[k] = hash;
                }
            }
        }
        assign(current, last, data);
    }

    @SuppressWarnings("unchecked")
    private static void assign(Object current, Object last, Object value) {
        if (last instanceof Integer) {
            List<Object> list = asList(current);
            list.set(listIndex(list, (Integer) last), value);
        } else if (last instanceof String) {
            if (!(current instanceof Map)) {
                throw new ApplyException("Key assignment in a non-compound");
            }
            ((Map<String, Object>) current).put((String) last, value);
        } else {
            throw new ApplyException("Unsupported array path");
        }
    }
}
