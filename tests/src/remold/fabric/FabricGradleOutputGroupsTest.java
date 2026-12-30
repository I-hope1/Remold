package remold.fabric;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class FabricGradleOutputGroupsTest {
    private static final String GROUPS = "fabric.classPathGroups";
    private static final String DEVELOPMENT = "fabric.development";
    private static final String SEP = File.pathSeparator;

    @Test
    void joinsClassesAndResourcesForTheSameSourceSet(@TempDir Path root) throws Exception {
        Path java = Files.createDirectories(root.resolve("build/classes/java/main"));
        Path kotlin = Files.createDirectories(root.resolve("build/classes/kotlin/main"));
        Path resources = Files.createDirectories(root.resolve("build/resources/main"));
        assertEquals(List.of(group(java, kotlin, resources)),
            apply(null, java, kotlin, resources));
    }

    @Test
    void keepsDifferentProjectsAndSourceSetsSeparate(@TempDir Path root) throws Exception {
        Path a = Files.createDirectories(root.resolve("a/build/classes/java/main"));
        Path ar = Files.createDirectories(root.resolve("a/build/resources/main"));
        Path b = Files.createDirectories(root.resolve("b/build/classes/java/main"));
        Path br = Files.createDirectories(root.resolve("b/build/resources/main"));
        Path t = Files.createDirectories(root.resolve("a/build/classes/java/test"));
        Path tr = Files.createDirectories(root.resolve("a/build/resources/test"));
        assertEquals(List.of(group(a, ar), group(b, br), group(t, tr)),
            apply(null, a, b, t, ar, br, tr));
    }

    @Test
    void retainsExistingGroupsAndDoesNotDuplicateTheCompletedGroup(@TempDir Path root) throws Exception {
        Path java = Files.createDirectories(root.resolve("build/classes/java/main"));
        Path resources = Files.createDirectories(root.resolve("build/resources/main"));
        Path customA = Files.createDirectories(root.resolve("custom/a"));
        Path customB = Files.createDirectories(root.resolve("custom/b"));
        String existing = group(customA, customB);
        List<String> expected = List.of(existing, group(java, resources));
        List<String> result = apply(existing, java, resources);
        assertEquals(expected, result);
        assertEquals(expected, apply(String.join(SEP + SEP, result), java, resources));
    }

    @Test
    void unrelatedSingleOutputsDoNotCreateAGroup(@TempDir Path root) throws Exception {
        Path a = Files.createDirectories(root.resolve("a/build/classes/java/main"));
        Path b = Files.createDirectories(root.resolve("b/build/resources/main"));
        assertNull(apply(null, a, b));
    }

    private static String group(Path... paths) {
        StringBuilder text = new StringBuilder();
        for (Path path : paths) {
            if (text.length() > 0) text.append(SEP);
            text.append(path);
        }
        return text.toString();
    }

    private static List<String> apply(String existing, Path... paths) {
        String oldGroups = System.getProperty(GROUPS);
        String oldDev = System.getProperty(DEVELOPMENT);
        try {
            restore(GROUPS, existing);
            System.setProperty(DEVELOPMENT, "true");
            assertEquals(existing, System.getProperty(GROUPS));
            FabricClassPathGroups.apply(group(paths));
            String result = System.getProperty(GROUPS);
            return result == null ? null : Arrays.asList(result.split(Pattern.quote(SEP + SEP)));
        } finally {
            restore(GROUPS, oldGroups);
            restore(DEVELOPMENT, oldDev);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }
}
