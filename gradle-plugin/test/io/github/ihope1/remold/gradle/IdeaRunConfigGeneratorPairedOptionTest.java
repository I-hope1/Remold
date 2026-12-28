package io.github.ihope1.remold.gradle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

class IdeaRunConfigGeneratorPairedOptionTest {
    @TempDir Path root;

    private String sync(String existing, List<String> args) throws Exception {
        Path dir = Files.createDirectories(root.resolve(".idea/runConfigurations"));
        Path xml = dir.resolve("Minecraft_Client.xml");
        Files.writeString(xml, "<component><configuration type=\"Application\">"
                + "<option name=\"VM_PARAMETERS\" value=\"" + IdeaRunConfigGenerator.xmlEscape(existing)
                + "\"/><method v=\"2\"/></configuration></component>");
        var conf = new RemoldResolvedConfig("Main", null, null, null, List.of(), "",
                args, List.of(), null, null);
        IdeaRunConfigGenerator.syncLoomRunConfigs(root.toFile(), conf, dir.toFile());
        String first = Files.readString(xml);
        IdeaRunConfigGenerator.syncLoomRunConfigs(root.toFile(), conf, dir.toFile());
        assertEquals(first, Files.readString(xml), "second sync must be a no-op");
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.toFile())
                .getElementsByTagName("option").item(0).getAttributes().getNamedItem("value").getNodeValue();
    }

    @Test
    void equalsExistingMatchesSplitPatchModule() throws Exception {
        String value = "java.logging=$PROJECT_DIR$/empty";
        assertEquals("--patch-module=" + value, sync("--patch-module=" + value,
                List.of("--patch-module", "java.logging=" + root.resolve("empty"))));
    }

    @Test
    void splitExistingMatchesEqualsPatchModuleAndPreservesQuoting() throws Exception {
        String existing = "--patch-module \"java.logging=$PROJECT_DIR$/empty dir\"";
        assertEquals(existing, sync(existing,
                List.of("--patch-module=java.logging=" + root.resolve("empty dir"))));
    }

    @Test
    void repeatedAddOpensWithDistinctValuesRemain() throws Exception {
        String first = "java.base/java.lang=ALL-UNNAMED";
        String second = "java.base/java.util=ALL-UNNAMED";
        String existing = "--add-opens=" + first;
        assertEquals(existing + " --add-opens " + second,
                sync(existing, List.of("--add-opens", first, "--add-opens", second, "--add-opens=" + second)));
    }

    @Test
    void previouslyDuplicatedEquivalentPairsAreRemoved() throws Exception {
        String value = "java.logging=$PROJECT_DIR$/empty";
        String first = "--patch-module=" + value;
        assertEquals(first + " -Ddemo=true",
                sync(first + " -Ddemo=true --patch-module " + value, List.of("--patch-module=" + value)));
    }
}
