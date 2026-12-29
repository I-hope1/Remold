package io.github.ihope1.remold.gradle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

class IdeaRunConfigLiteralArgsTest {
    @TempDir Path root;

    private RemoldResolvedConfig conf(List<String> jvm, List<String> app) {
        return new RemoldResolvedConfig("Main", null, null, null, List.of(), "",
                jvm, app, null, null);
    }

    private String option(Path xml, String name) throws Exception {
        var nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.toFile())
                .getElementsByTagName("option");
        for (int i = 0; i < nodes.getLength(); i++) {
            var attrs = nodes.item(i).getAttributes();
            if (attrs.getNamedItem("name") != null && name.equals(attrs.getNamedItem("name").getNodeValue())) {
                return attrs.getNamedItem("value").getNodeValue();
            }
        }
        throw new AssertionError(name);
    }

    @Test
    void jvmArgumentPreservesRegexAndPortableAgentPath() throws Exception {
        String regex = "-Ddemo.pattern=\\d+";
        String agent = "-javaagent:" + root.toAbsolutePath() + "/remold-agent.jar";
        Path xml = IdeaRunConfigGenerator.generate(root.toFile(), "Example",
                conf(List.of(regex, agent), List.of()), false, false).toPath();
        assertEquals(regex + " -javaagent:$PROJECT_DIR$/remold-agent.jar", option(xml, "VM_PARAMETERS"));
    }

    @Test
    void programArgumentPreservesLiteralBackslash() throws Exception {
        Path xml = IdeaRunConfigGenerator.generate(root.toFile(), "Example",
                conf(List.of(), List.of("\\w+")), false, false).toPath();
        assertEquals("\\w+", option(xml, "PROGRAM_PARAMETERS"));
    }

    @Test
    void generatedOptionsPreserveAttributeWhitespace() throws Exception {
        String jvm = "-Ddemo.label=line1\nline2\tend";
        String app = "first\r\nsecond\tthird";
        Path xml = IdeaRunConfigGenerator.generate(root.toFile(), "Example",
                conf(List.of(jvm), List.of(app)), false, false).toPath();
        assertEquals("\"" + jvm + "\"", option(xml, "VM_PARAMETERS"));
        assertEquals("\"" + app + "\"", option(xml, "PROGRAM_PARAMETERS"));
    }

    @Test
    void loomSyncPreservesWhitespaceAndIsIdempotent() throws Exception {
        Path dir = Files.createDirectories(root.resolve(".idea/runConfigurations"));
        Path xml = dir.resolve("Minecraft_Client.xml");
        Files.writeString(xml, "<component><configuration type=\"Application\">"
                + "<option name=\"VM_PARAMETERS\" value=\"-Ddemo.flag=old\"/>"
                + "<method v=\"2\"/></configuration></component>");
        assertEquals("-Ddemo.flag=old", option(xml, "VM_PARAMETERS"));
        String multiline = "-Ddemo.label=one\t two\nthree";
        var conf = conf(List.of(multiline), List.of());
        IdeaRunConfigGenerator.syncLoomRunConfigs(root.toFile(), conf, dir.toFile());
        assertEquals("-Ddemo.flag=old \"" + multiline + "\"", option(xml, "VM_PARAMETERS"));
        String once = Files.readString(xml);
        IdeaRunConfigGenerator.syncLoomRunConfigs(root.toFile(), conf, dir.toFile());
        assertEquals(once, Files.readString(xml));
    }

    @Test
    void distinctLiteralOptionsAreNotDeduplicated() throws Exception {
        Path dir = Files.createDirectories(root.resolve(".idea/runConfigurations"));
        Path xml = dir.resolve("Minecraft_Client.xml");
        Files.writeString(xml, "<component><configuration type=\"Application\">"
                + "<option name=\"VM_PARAMETERS\" value=\"-Ddemo.pattern=/d+\"/>"
                + "<method v=\"2\"/></configuration></component>");
        var conf = conf(List.of("-Ddemo.pattern=\\d+"), List.of());
        IdeaRunConfigGenerator.syncLoomRunConfigs(root.toFile(), conf, dir.toFile());
        assertEquals("-Ddemo.pattern=/d+ -Ddemo.pattern=\\d+", option(xml, "VM_PARAMETERS"));
        String once = Files.readString(xml);
        IdeaRunConfigGenerator.syncLoomRunConfigs(root.toFile(), conf, dir.toFile());
        assertEquals(once, Files.readString(xml));
    }
}
