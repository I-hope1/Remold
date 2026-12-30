package io.github.ihope1.remold.gradle;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoldResolvedConfigSnapshotTest {

    private RemoldResolvedConfig config(List<File> dirs, List<String> jvm, List<String> app) {
        return new RemoldResolvedConfig("Main", "java", null, null, dirs, "", jvm, app, null, null);
    }

    @Test
    void watchDirsAreDetachedFromConstructorInput() {
        File first = new File("first");
        List<File> dirs = new ArrayList<>(Arrays.asList(first));
        RemoldResolvedConfig conf = config(dirs, null, null);
        assertEquals(Arrays.asList(first), conf.getAllWatchDirs());

        dirs.set(0, new File("replacement"));
        dirs.add(new File("later"));
        assertEquals(Arrays.asList(first), conf.getAllWatchDirs());
        assertThrows(UnsupportedOperationException.class, () -> conf.getAllWatchDirs().clear());
    }

    @Test
    void jvmArgsAreDetachedFromConstructorInput() {
        List<String> jvm = new ArrayList<>(Arrays.asList("-Ddemo=old"));
        RemoldResolvedConfig conf = config(null, jvm, null);
        assertEquals(Arrays.asList("-Ddemo=old"), conf.getJvmArgs());

        jvm.set(0, "-Ddemo=new");
        jvm.add("-Xmx1g");
        assertEquals(Arrays.asList("-Ddemo=old"), conf.getJvmArgs());
        assertThrows(UnsupportedOperationException.class, () -> conf.getJvmArgs().add("-Dother=1"));
    }

    @Test
    void appArgsAreDetachedFromConstructorInput() {
        List<String> app = new ArrayList<>(Arrays.asList("first", ""));
        RemoldResolvedConfig conf = config(null, null, app);
        assertEquals(Arrays.asList("first", ""), conf.getAppArgs());

        app.clear();
        assertEquals(Arrays.asList("first", ""), conf.getAppArgs());
        assertThrows(UnsupportedOperationException.class, () -> conf.getAppArgs().add("later"));
    }

    @Test
    void absentAndEmptyListsRemainEmpty() {
        RemoldResolvedConfig absent = config(null, null, null);
        assertTrue(absent.getAllWatchDirs().isEmpty());
        assertTrue(absent.getJvmArgs().isEmpty());
        assertTrue(absent.getAppArgs().isEmpty());

        RemoldResolvedConfig empty = config(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        assertTrue(empty.getAllWatchDirs().isEmpty());
        assertTrue(empty.getJvmArgs().isEmpty());
        assertTrue(empty.getAppArgs().isEmpty());
    }
}
