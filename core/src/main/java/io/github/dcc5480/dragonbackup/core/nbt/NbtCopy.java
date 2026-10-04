package io.github.dcc5480.dragonbackup.core.nbt;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Deep copies of NBT trees (scalars and strings are immutable and shared). */
public final class NbtCopy {
    private NbtCopy() {
    }

    @SuppressWarnings("unchecked")
    public static Object deepCopy(Object v) {
        if (v instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) v;
            LinkedHashMap<String, Object> out = new LinkedHashMap<>((int) (m.size() / 0.75f) + 1);
            for (Map.Entry<String, Object> e : m.entrySet()) {
                out.put(e.getKey(), deepCopy(e.getValue()));
            }
            return out;
        }
        if (v instanceof NbtList) {
            NbtList l = (NbtList) v;
            if (l.isTypedEmpty() && l.isEmpty()) {
                return NbtList.typedEmpty(l.emptyType);
            }
            NbtList out = l.isTypedEmpty() ? NbtList.typedEmpty(l.emptyType) : new NbtList(l.size());
            for (Object item : l) {
                out.add(deepCopy(item));
            }
            return out;
        }
        if (v instanceof List) {
            List<Object> l = (List<Object>) v;
            NbtList out = new NbtList(l.size());
            for (Object item : l) {
                out.add(deepCopy(item));
            }
            return out;
        }
        if (v instanceof byte[]) {
            return ((byte[]) v).clone();
        }
        if (v instanceof int[]) {
            return ((int[]) v).clone();
        }
        if (v instanceof long[]) {
            return ((long[]) v).clone();
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    public static LinkedHashMap<String, Object> deepCopyMap(Map<String, Object> m) {
        return (LinkedHashMap<String, Object>) deepCopy(m);
    }
}
