package io.github.ihope1.remold.gradle;

import org.gradle.api.Project;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GradlePluginGuardFixesTest {

    @Test
    void computeExtraJvmArgsKeepsDistinctPairedOptionsAndDeduplicatesMatchingPairs() {
        List<String> existing = Arrays.asList(
                "--add-opens", "java.base/java.lang=ALL-UNNAMED",
                "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED"
        );
        List<String> incoming = Arrays.asList(
                "--add-opens", "java.base/java.lang=ALL-UNNAMED",
                "--add-opens", "java.base/java.util=ALL-UNNAMED",
                "--add-exports", "java.base/jdk.internal.misc=ALL-UNNAMED",
                "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED",
                "--add-opens", "java.base/java.util=ALL-UNNAMED"
        );

        List<String> added = RemoldPlugin.computeExtraJvmArgs(existing, incoming);

        assertEquals(Arrays.asList(
                "--add-opens", "java.base/java.util=ALL-UNNAMED",
                "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED"
        ), added);
    }

    @Test
    void cacheDeleteDoesNotFollowDirectorySymlinks(@TempDir Path tempDir) throws Exception {
        Path outsideDir = tempDir.resolve("outside");
        Files.createDirectories(outsideDir);
        Path secretFile = outsideDir.resolve("keep.txt");
        Files.writeString(secretFile, "important", StandardCharsets.UTF_8);

        Path cacheDir = tempDir.resolve("cache");
        Files.createDirectories(cacheDir);
        Path linkedDir = cacheDir.resolve("linked-outside");
        try {
            Files.createSymbolicLink(linkedDir, outsideDir);
        } catch (UnsupportedOperationException | SecurityException | java.io.IOException e) {
            // Skip symlink creation on platforms/permissions where symlinks are unavailable
            return;
        }

        CleanRemoldCacheTask.IOExceptionlessDelete.delete(cacheDir.toFile());

        assertFalse(Files.exists(cacheDir));
        assertTrue(Files.exists(secretFile), "Target file outside cache must remain untouched");
    }

    @Test
    void buildTriggerWriterCleansUpTempFileWhenMoveFails(@TempDir Path tempDir) throws Exception {
        // Make markerFile path an existing non-empty directory so Files.move fails deterministically
        Path markerAsDir = tempDir.resolve("remold").resolve("build-trigger");
        Files.createDirectories(markerAsDir);
        Files.writeString(markerAsDir.resolve("blocker"), "x", StandardCharsets.UTF_8);

        BuildTriggerWriter.write(markerAsDir.toFile(), "classes", 123456L, null);

        Path parentDir = markerAsDir.getParent();
        try (var stream = Files.list(parentDir)) {
            List<String> leftoverTmps = stream
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.contains(".tmp-"))
                    .toList();
            assertTrue(leftoverTmps.isEmpty(), "Temporary trigger files must not leak on move failure: " + leftoverTmps);
        }
    }

    @Test
    void resolveBuildModeUsesLocaleRootUnderTurkishLocale(@TempDir Path tempDir) {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
            RemoldExtension ext = new RemoldExtension();
            ext.setBuildMode("IDEA");
            assertEquals("idea", RemoldConfigResolver.resolveBuildMode(project, ext));
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test
    void makePortableArgumentHandlesEmptyRootGracefully() {
        File emptyRoot = new File("") {
            @Override
            public String getAbsolutePath() {
                return "";
            }
        };
        assertEquals("-Dfoo=bar", IdeaRunConfigGenerator.makePortableArgument("-Dfoo=bar", emptyRoot));
    }

    @Test
    void explicitPluginJarIsPassedEvenWithoutNamedPlugins(@TempDir Path tempDir) throws Exception {
        File agentJar = TestAgentJars.current(tempDir.toFile(), "0.3.0", "remold-agent.jar");
        Path customPlugin = tempDir.resolve("custom-remold-plugin.jar");
        Files.writeString(customPlugin, "dummy-plugin-jar", StandardCharsets.UTF_8);

        Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        project.getPluginManager().apply("java");

        RemoldExtension ext = new RemoldExtension();
        ext.setMainClass("com.example.Main");
        ext.setAgentJar(agentJar.getAbsolutePath());
        ext.pluginJar(customPlugin.toFile());

        RemoldResolvedConfig resolved = new RemoldConfigResolver().resolve(project, ext);
        boolean hasPluginJarsArg = resolved.getJvmArgs().stream()
                .anyMatch(a -> a.startsWith("-Dremold.plugin.jars=") && a.contains("custom-remold-plugin.jar"));
        assertTrue(hasPluginJarsArg,
                "Explicit pluginJar(...) must emit -Dremold.plugin.jars even when plugins(...) is empty; got: "
                        + resolved.getJvmArgs());
    }

    @Test
    void downloadUrlsDoNotDuplicateVPrefixWhenVersionStartsWithV() {
        List<String> agentUrls = RemoldConfigResolver.agentDownloadUrls("v0.3.0");
        assertTrue(agentUrls.stream().noneMatch(u -> u.contains("/vv")),
                "Agent download URLs must not contain double vv prefix: " + agentUrls);
        assertEquals("https://github.com/I-hope1/Remold/releases/download/v0.3.0/remold-agent.jar",
                agentUrls.get(0));

        List<String> pluginUrls = RemoldConfigResolver.pluginDownloadUrls("arc", "v0.3.0");
        assertTrue(pluginUrls.stream().noneMatch(u -> u.contains("/vv")),
                "Plugin download URLs must not contain double vv prefix: " + pluginUrls);
        assertEquals("https://github.com/I-hope1/Remold/releases/download/v0.3.0/remold-plugin-arc-0.3.0.jar",
                pluginUrls.get(0));
    }
}
