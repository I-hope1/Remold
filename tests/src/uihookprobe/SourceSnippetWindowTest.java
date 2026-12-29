package uihookprobe;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import remold.uihook.SourceSnippet;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceSnippetWindowTest {
    @Test
    void maximumContextShowsWholeSourceWithoutOverflow(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("MyUI.java");
        Files.write(file, List.of("first", "target", "last"));
        SourceSnippet snippet = SourceSnippet.fromFile(file, "MyUI", "build", 2, Integer.MAX_VALUE);
        assertEquals(List.of(new SourceSnippet.Line(1, "first"), new SourceSnippet.Line(2, "target"),
                new SourceSnippet.Line(3, "last")), snippet.lines());
        assertNull(snippet.note());
        assertTrue(snippet.text().contains("> 2 | target"), snippet.text());
    }

    @Test
    void staleTargetWithMaximumContextStillShowsAvailableSource(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("MyUI.java");
        Files.write(file, List.of("first", "last"));
        SourceSnippet snippet = SourceSnippet.fromFile(file, "MyUI", "build", 3, Integer.MAX_VALUE);
        assertEquals(List.of(new SourceSnippet.Line(1, "first"), new SourceSnippet.Line(2, "last")), snippet.lines());
        assertTrue(snippet.note().contains("outside the file"), snippet.text());
        assertFalse(snippet.text().contains("> "));
    }

    @Test
    void ordinaryContextRemainsBounded(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("MyUI.java");
        Files.write(file, List.of("first", "target", "last"));
        SourceSnippet snippet = SourceSnippet.fromFile(file, "MyUI", "build", 2, 0);
        assertEquals(List.of(new SourceSnippet.Line(2, "target")), snippet.lines());
        assertNull(snippet.note());
    }
}
