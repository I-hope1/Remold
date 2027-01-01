package io.github.ihope1.remold.gradle;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Regression coverage for {@code makePortable}: the project root must be folded into $PROJECT_DIR$
 * without shifting the cut position, even when case folding changes the string length.
 */
class IdeaRunConfigPortableRootTest {
    @TempDir Path root;

    @Test
    void portablePathSurvivesCaseFoldingThatChangesLength() throws Exception {
        // U+0130 lowercases to two chars, so any index taken from the folded copy is off by one.
        Path projectRoot = Files.createDirectories(root.resolve("m\u0130nd-project"));
        String absolute = projectRoot.resolve("build").resolve("libs").resolve("mod.jar").toString();
        assertEquals("$PROJECT_DIR$/build/libs/mod.jar",
                IdeaRunConfigGenerator.makePortable(absolute, projectRoot.toFile()));
    }

    @Test
    void unrelatedPathIsReturnedUnchanged() throws Exception {
        Path projectRoot = Files.createDirectories(root.resolve("remold-project"));
        String other = root.resolve("other").resolve("mod.jar").toString();
        assertEquals(other.replace('\\', '/'),
                IdeaRunConfigGenerator.makePortable(other, projectRoot.toFile()));
    }

    @Test
    void siblingDirectorySharingRootPrefixIsNotCorrupted() throws Exception {
        Path projectRoot = Files.createDirectories(root.resolve("app"));
        Path siblingJar = Files.createDirectories(root.resolve("app-extra").resolve("libs")).resolve("mod.jar");
        String siblingPath = siblingJar.toString();

        assertEquals(siblingPath.replace('\\', '/'),
                IdeaRunConfigGenerator.makePortable(siblingPath, projectRoot.toFile()));

        String arg = "-javaagent:" + projectRoot.resolve(".gradle/remold/remold-agent.jar")
                + "=" + projectRoot.resolve("build/classes") + java.io.File.pathSeparator + siblingPath;
        String portable = IdeaRunConfigGenerator.makePortableArgument(arg, projectRoot.toFile());
        assertEquals("-javaagent:$PROJECT_DIR$/.gradle/remold/remold-agent.jar=$PROJECT_DIR$/build/classes"
                + java.io.File.pathSeparator + siblingPath, portable);
    }

    @Test
    void differentlyCasedSiblingIsNotTheProjectOnUnix() throws Exception {
        Path projectRoot = Files.createDirectories(root.resolve("CaseProject"));
        String other = root.resolve("caseproject").resolve("build").resolve("mod.jar").toString();
        String expected = java.io.File.separatorChar == '\\'
                ? "$PROJECT_DIR$/build/mod.jar" : other.replace('\\', '/');
        assertEquals(expected, IdeaRunConfigGenerator.makePortable(other, projectRoot.toFile()));
        assertEquals("$PROJECT_DIR$/build/mod.jar", IdeaRunConfigGenerator.makePortable(
                projectRoot.resolve("build/mod.jar").toString(), projectRoot.toFile()));
    }
}
