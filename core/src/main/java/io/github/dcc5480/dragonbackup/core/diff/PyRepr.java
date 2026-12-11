package io.github.dcc5480.dragonbackup.core.diff;

import java.math.BigDecimal;
import java.util.Locale;

/**
 * Python's text forms of values, where stored diffs depend on them: block state names hashed
 * into block_hashes (Level2) and section Y keys (DiffEngine). They come from the retired
 * Python engine and cannot change without changing what stored diffs mean.
 */
final class PyRepr {
    private PyRepr() {
    }

    /** Python's repr() of a float (shortest round-tripping digits). */
    static String floatRepr(double d) {
        if (Double.isNaN(d)) {
            return "nan";
        }
        if (Double.isInfinite(d)) {
            return d > 0 ? "inf" : "-inf";
        }
        if (d == 0) {
            return (Double.doubleToRawLongBits(d) < 0) ? "-0.0" : "0.0";
        }
        String sci = null;
        for (int p = 0; p <= 17; p++) {
            String s = String.format(Locale.ROOT, "%." + p + "e", d);
            if (Double.parseDouble(s) == d) {
                sci = s;
                break;
            }
        }
        int e = sci.indexOf('e');
        String mantissa = sci.substring(0, e);
        int exponent = Integer.parseInt(sci.substring(e + 1));
        boolean negative = mantissa.startsWith("-");
        String digits = mantissa.replace("-", "").replace(".", "");
        while (digits.length() > 1 && digits.endsWith("0")) {
            digits = digits.substring(0, digits.length() - 1);
        }
        String sign = negative ? "-" : "";
        if (exponent < -4 || exponent >= 16) {
            String m = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
            return sign + m + "e" + (exponent < 0 ? "-" : "+") + String.format(Locale.ROOT, "%02d", Math.abs(exponent));
        }
        String plain = new BigDecimal(sign + digits.charAt(0) + (digits.length() > 1 ? "." + digits.substring(1) : "") + "E" + exponent)
                .toPlainString();
        if (!plain.contains(".")) {
            plain += ".0";
        }
        return plain;
    }

    /** Python string ordering: by code point. */
    static int compareCodePoints(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int ca = a.codePointAt(i);
            int cb = b.codePointAt(j);
            if (ca != cb) {
                return Integer.compare(ca, cb);
            }
            i += Character.charCount(ca);
            j += Character.charCount(cb);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }
}
