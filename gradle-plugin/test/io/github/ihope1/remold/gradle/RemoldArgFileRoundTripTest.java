package io.github.ihope1.remold.gradle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoldArgFileRoundTripTest {
    @Test
    void preservesOrdinaryArguments(@TempDir Path tmp) throws Exception {
        assertRoundTrip(tmp, "ordinary value", List.of("", "a b", "C:\\a\\b", "C:\\a b\\c", "quote\"and'quote", "#text"));
    }

    @Test
    void preservesLineBreaksInJvmAndProgramArguments(@TempDir Path tmp) throws Exception {
        assertRoundTrip(tmp, "first\nsecond\rthird", List.of("before\nafter", "before\rafter", "a\r\nb", "\n", "\r"));
    }

    @Test
    void preservesLiteralBackslashSequencesAndWhitespace(@TempDir Path tmp) throws Exception {
        assertRoundTrip(tmp, "literal \\n and actual\ttab", List.of("\\n", "literal \\r", "a\tb", "a\fb", "a \\\nb"));
    }

    private static void assertRoundTrip(Path tmp, String property, List<String> args) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        if (!Files.isRegularFile(java)) java = java.resolveSibling("java.exe");
        Path classes = Path.of(RemoldArgFileEcho.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> tokens = new ArrayList<>();
        tokens.add("-Dremold.argfile.test=" + property);
        tokens.add("-cp");
        tokens.add(classes.toString());
        tokens.add(RemoldArgFileEcho.class.getName());
        Path result = tmp.resolve("received.txt");
        tokens.add(result.toString());
        tokens.addAll(args);
        Path argsFile = tmp.resolve("remold.args");
        Files.write(argsFile, tokens.stream().map(GenerateRemoldScriptTask::formatArgFileToken).toList(), StandardCharsets.UTF_8);
        Path output = tmp.resolve("stdout.txt");
        Path errors = tmp.resolve("stderr.txt");
        Process child = new ProcessBuilder(java.toString(), "@" + argsFile)
                .redirectOutput(output.toFile()).redirectError(errors.toFile()).start();
        try {
            assertTrue(child.waitFor(20, TimeUnit.SECONDS), "java launcher did not finish");
            assertEquals(0, child.exitValue(), Files.readString(errors));
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
        List<String> expected = new ArrayList<>();
        expected.add(property);
        expected.addAll(args);
        assertEquals(expected.stream().map(RemoldArgFileEcho::encode).toList(),
                Files.readAllLines(result, StandardCharsets.UTF_8));
    }
}

class RemoldArgFileEcho {
    public static void main(String[] args) throws Exception {
        List<String> lines = new ArrayList<>();
        lines.add(encode(System.getProperty("remold.argfile.test")));
        for (int i = 1; i < args.length; i++) lines.add(encode(args[i]));
        Files.write(Path.of(args[0]), lines, StandardCharsets.UTF_8);
    }

    static String encode(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
