package io.github.dcc5480.dragonbackup.core.snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/** What a line of a rule file takes (docs/command-line.md, "Patterns"). */
class IgnorePatternTest {
    private static void check(String pattern, String taken, String left) {
        IgnorePattern p = IgnorePattern.parse(pattern);
        for (String path : taken.split("\\|")) {
            assertTrue(p.matches(path), pattern + " takes " + path);
        }
        for (String path : left.split("\\|")) {
            assertTrue(!p.matches(path), pattern + " leaves " + path);
        }
    }

    @Test
    void namesAnywhereOrAtTheTop() {
        check("logs", "logs|logs/|logs/a|x/y/logs|x/logs/a/b", "log|logs2|x/alogs/a|Logs");
        check("logs/", "logs/|logs/a|x/logs/a/b", "logs|x/logs");
        check("/logs/", "logs/|logs/a", "logs|x/logs/|x/logs/a");
        check("config/a.toml", "config/a.toml|config/a.toml/b", "x/config/a.toml|config/a|config/axtoml");
        check("*.log", "a.log|.log|x/a.log|a.log/b", "a.logs|alog");
        check("*", "a|a/b|.a/", "");
    }

    @Test
    void gaps() {
        check("**/logs", "logs|a/logs|a/b/logs/c", "a/xlogs");
        check("a/**/b", "a/b|a/x/b|a/x/y/b/c", "b|a/xb|x/a/b|ab");
        check("a/**/**/b", "a/b|a/x/b", "ab");
        check("a/**", "a/|a/b|a/b/c", "a|x/a/b");
        check("a/**/", "a/b/|a/b/c", "a|a/|a/b");
        check("a/**/*.x", "a/1.x|a/b/1.x", "1.x|a/x");
        check("**", "a|a/b/c", "");
        check("**/", "a/|a/b", "a");
        check("/**/", "a/|a/b", "a");
        // not between slashes: a plain "*"
        check("a**", "a|abc|x/ab/c", "ba");
        check("a/***/b", "a/x/b", "a/b|a/x/y/b");
    }

    @Test
    void oneCharacter() {
        check("a?c", "abc|a?c|a\u00e9c|a\ud83d\ude00c", "ac|abbc|a/c");
        check("[a-c]x", "ax|bx|cx", "dx|x|-x");
        check("[!a-c]x", "dx|-x", "ax|x|d/x");
        check("a[!b]c", "axc", "a/c|abc");
        check("[^a]x", "bx|^x", "ax");
        check("[]a]x", "]x|ax", "bx");
        check("[!]a]x", "bx", "]x|ax");
        check("[a-]x", "ax|-x", "bx");
        check("[a&&b]x", "&x|ax|bx", "cx");
        check("[a\\]b]x", "]x|bx", "\\x|b]x");
        check("[\\a-\\c]x", "bx", "\\x|-x");
        check("[a", "[a", "a");
        check("[\ud83d\ude00\u00e9]x", "\ud83d\ude00x|\u00e9x", "x|ax");
    }

    @Test
    void plainCharacters() {
        check("x\\[1].txt", "x[1].txt", "x1.txt");
        check("\\*a", "*a", "ba|a");
        check("\\!a", "!a", "a");
        check("\\#a", "#a", "a");
        check("a\\?", "a?", "ab");
        check("a.b", "a.b", "axb");
        check("a+(b)$", "a+(b)$", "aab");
    }

    @Test
    void lines() {
        for (String nothing : new String[] {"", "  ", "# a", " #a", "/", "!", "!/"}) {
            assertNull(IgnorePattern.parse(nothing), nothing);
        }
        check("  a \t", "a", "a |  a");
        check("a\\ ", "a ", "a");
        check("a\\  ", "a ", "a|a  ");
        assertEquals(true, IgnorePattern.parse("a").include);
        assertEquals(false, IgnorePattern.parse("!a").include);
        check("!a", "a", "!a");
        for (String invalid : new String[] {"\\", "a\\", "a\\/b", "[b-a]"}) {
            assertThrows(IllegalArgumentException.class, () -> IgnorePattern.parse(invalid), invalid);
        }
    }

    @Test
    void manyStarsTakeNoLonger() {
        StringBuilder pattern = new StringBuilder();
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            pattern.append("*a");
            name.append("aa");
        }
        String path = name + "/" + name + "/" + name;
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> assertTrue(!IgnorePattern.parse("**/" + pattern + "b/**/" + pattern + "b").matches(path)));
    }
}
