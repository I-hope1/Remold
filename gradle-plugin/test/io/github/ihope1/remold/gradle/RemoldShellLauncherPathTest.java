package io.github.ihope1.remold.gradle;

import org.gradle.api.Project;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoldShellLauncherPathTest {
    @Test
    void preservesLiteralWorkingAndExecutablePaths(@TempDir Path root) throws Exception {
        if (File.separatorChar != '/' || !Files.isExecutable(Path.of("/bin/bash"))) return;

        Path work = Files.createDirectory(root.resolve("work$REMOLD_UNSET'path"));
        Path java = root.resolve("java$REMOLD_UNSET'path");
        Files.writeString(java, "#!/bin/sh\nprintf '%s\\n' \"$PWD\" \"$@\" > \"$RESULT\"\n");
        assertTrue(java.toFile().setExecutable(true));
        Path result = root.resolve("result.txt");
        Path build = root.resolve("build");

        Project project = ProjectBuilder.builder().withProjectDir(root.toFile()).build();
        GenerateRemoldScriptTask task = project.getTasks()
                .create("generateRemoldScript", GenerateRemoldScriptTask.class);
        task.setBuildOutputDir(build.toFile());
        task.setWorkingDir(work.toFile());
        task.setExecutable(java.toString());
        task.setMainClass("example.Main");
        task.setEnvironment(Map.of("RESULT", result.toString()));
        task.generate();

        ProcessBuilder launch = new ProcessBuilder("/bin/bash", build.resolve("run-remold.sh").toString(), "extra arg");
        launch.environment().remove("REMOLD_UNSET");
        Process process = launch.redirectErrorStream(true).redirectOutput(root.resolve("launcher.log").toFile()).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "launcher timed out");
            assertEquals(0, process.exitValue(), Files.readString(root.resolve("launcher.log")));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        List<String> lines = Files.readAllLines(result);
        assertEquals(work.toRealPath(), Path.of(lines.get(0)).toRealPath());
        assertEquals("@" + build.toRealPath().resolve("remold/remold.args"), lines.get(1));
        assertEquals("extra arg", lines.get(2));
    }
}
