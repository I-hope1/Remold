package io.github.ihope1.remold.gradle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Element;

import static org.junit.jupiter.api.Assertions.*;

class IdeaRunConfigEmptyOptionsTest {
    @TempDir Path root;

    private RemoldResolvedConfig config(List<String> args) {
        return new RemoldResolvedConfig("Main", null, null, null, List.of(), "",
                args, List.of(), null, null);
    }

    private Path writeConfig(boolean gradle, String option) throws Exception {
        Path dir = Files.createDirectories(root.resolve(".idea/runConfigurations"));
        Path xml = dir.resolve(gradle ? "Minecraft_Server.xml" : "Minecraft_Client.xml");
        String body = gradle
                ? "<configuration type=\"GradleRunConfiguration\"><ExternalSystemSettings>"
                  + option + "<option name=\"taskNames\"><list><option value=\"runServer\" /></list></option>"
                  + "</ExternalSystemSettings><method v=\"2\" /></configuration>"
                : "<configuration type=\"Application\">" + option
                  + "<method v=\"2\"><option name=\"Make\" enabled=\"true\" /></method></configuration>";
        Files.writeString(xml, "<component>" + body + "</component>");
        return xml;
    }

    private Element option(Path xml, String name) throws Exception {
        var nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.toFile())
                .getElementsByTagName("option");
        for (int i = 0; i < nodes.getLength(); i++) {
            Element node = (Element) nodes.item(i);
            if (name.equals(node.getAttribute("name"))) return node;
        }
        throw new AssertionError(name);
    }

    private void sync(Path xml, List<String> args) throws Exception {
        IdeaRunConfigGenerator.syncLoomRunConfigs(root.toFile(), config(args), xml.getParent().toFile());
    }

    private void assertInjects(boolean gradle, String name, String initial) throws Exception {
        Path xml = writeConfig(gradle, initial);
        assertEquals("", option(xml, name).getAttribute("value"));
        List<String> args = List.of("-Ddemo.flag=true");
        sync(xml, args);
        assertEquals("-Ddemo.flag=true", option(xml, name).getAttribute("value"));
        if (gradle) {
            assertTrue(Files.readString(xml).contains("value=\"runServer\""));
            assertFalse(Files.readString(xml).contains("name=\"Make\""));
        }
        String first = Files.readString(xml);
        sync(xml, args);
        assertEquals(first, Files.readString(xml), "second sync must be a no-op");
    }

    @Test
    void applicationNameOnlyOptionBecomesPopulated() throws Exception {
        assertInjects(false, "VM_PARAMETERS", "<option name=\"VM_PARAMETERS\" />");
    }

    @Test
    void gradleNameOnlyOptionBecomesPopulated() throws Exception {
        assertInjects(true, "vmOptions", "<option name=\"vmOptions\"/>");
    }

    @Test
    void explicitEmptyValueStillWorks() throws Exception {
        assertInjects(false, "VM_PARAMETERS", "<option name=\"VM_PARAMETERS\" value=\"\"/>");
    }

    @Test
    void noArgumentsLeavesAbsentValueUnchanged() throws Exception {
        Path xml = writeConfig(false, "<option name=\"VM_PARAMETERS\" />");
        assertFalse(option(xml, "VM_PARAMETERS").hasAttribute("value"));
        String before = Files.readString(xml);
        sync(xml, List.of());
        assertEquals(before, Files.readString(xml));
    }
}
