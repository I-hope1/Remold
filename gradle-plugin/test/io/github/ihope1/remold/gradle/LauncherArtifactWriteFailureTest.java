package io.github.ihope1.remold.gradle;

import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A launcher artifact that could not be written must never be reported as generated.
 *
 * <p>Both generators used to report success even when the file system refused the write, so the user
 * was told the launch script / IDEA run configuration was ready while the IDE and the shell kept
 * reading the previous file or nothing at all. The two cases below pin the failure on the only
 * observable end points: the returned file and the task outcome.</p>
 */
class LauncherArtifactWriteFailureTest {

    @Test
    void ideaRunConfigIsNotReportedWhenTheXmlCannotBeWritten(@TempDir Path tempDir) throws IOException {
        // An existing directory at the XML path makes the write fail deterministically.
        Files.createDirectories(tempDir.resolve(".idea/runConfigurations/Run_with_Remold.xml"));

        RemoldResolvedConfig conf = new RemoldResolvedConfig(
                "com.example.Main",
                "java",
                null,
                null,
                Collections.emptyList(),
                "",
                List.of("-Xmx512m"),
                Collections.emptyList(),
                null,
                null,
                "gradle"
        );

        File generated = IdeaRunConfigGenerator.generate(tempDir.toFile(), "Example", conf, false, false);

        assertNull(generated,
                "a run configuration whose XML could not be written must not be reported as generated");
    }

    @Test
    void generateRemoldScriptFailsWhenTheShellScriptCannotBeWritten(@TempDir Path tempDir) throws IOException {
        File buildDir = tempDir.resolve("build").toFile();
        assertTrue(buildDir.mkdirs(), "test must be able to create its build directory");
        // An existing directory at the script path makes the write fail deterministically.
        assertTrue(new File(buildDir, "run-remold.sh").mkdirs(), "test must be able to block the script path");

        Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        GenerateRemoldScriptTask task = project.getTasks()
                .create("generateRemoldScript", GenerateRemoldScriptTask.class);
        task.setBuildOutputDir(buildDir);
        task.setMainClass("com.example.Main");
        task.setExecutable("java");

        GradleException failure = assertThrows(GradleException.class, task::generate);

        assertTrue(failure.getMessage().contains("run-remold.sh"),
                "the failure must name the script that could not be written: " + failure.getMessage());
    }
}
