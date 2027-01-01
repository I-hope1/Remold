package io.github.ihope1.remold.gradle;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.gradle.api.Project;
import org.gradle.api.logging.Logger;
import org.gradle.api.logging.Logging;

/**
 * Generates and synchronizes IntelliJ IDEA run configurations for Remold.
 */
public final class IdeaRunConfigGenerator {

    private static final Logger LOGGER = Logging.getLogger(IdeaRunConfigGenerator.class);

    private IdeaRunConfigGenerator() {}

    public static File generate(Project project, RemoldResolvedConfig conf, boolean shouldAutoDeploy, boolean isLoom) {
        return generate(project.getRootDir(), project.getName(), conf, shouldAutoDeploy, isLoom);
    }

    /**
     * Generates {@code .idea/runConfigurations/Run_with_Remold.xml} and merges the Remold JVM arguments
     * into the existing Fabric Loom run configurations.
     *
     * @return the written configuration file, or {@code null} when it could not be written - callers must
     *         not report a ready run configuration in that case
     */
    public static File generate(File rootDir, String projectName, RemoldResolvedConfig conf, boolean shouldAutoDeploy, boolean isLoom) {
        File ideaRunDir = new File(rootDir, ".idea/runConfigurations");
        if (!ideaRunDir.exists()) {
            ideaRunDir.mkdirs();
        }

        String portableJvmArgs = joinPortable(conf.getJvmArgs(), rootDir);
        String portableAppArgs = joinPortable(conf.getAppArgs(), rootDir);

        String jrePath = conf.getExecutableHome() != null ? conf.getExecutableHome().replace('\\', '/') : "";
        boolean hasCustomJre = !jrePath.isEmpty();

        File xmlFile = new File(ideaRunDir, "Run_with_Remold.xml");
        StringBuilder sb = new StringBuilder();
        sb.append("<component name=\"ProjectRunConfigurationManager\">\n");

        if (isLoom) {
            sb.append("  <configuration default=\"false\" name=\"Run with Remold\" type=\"GradleRunConfiguration\" factoryName=\"Gradle\">\n");
            sb.append("    <ExternalSystemSettings>\n");
            sb.append("      <option name=\"executionName\" />\n");
            sb.append("      <option name=\"externalProjectPath\" value=\"$PROJECT_DIR$\" />\n");
            sb.append("      <option name=\"externalSystemIdString\" value=\"GRADLE\" />\n");
            sb.append("      <option name=\"scriptParameters\" value=\"\" />\n");
            sb.append("      <option name=\"taskDescriptions\">\n");
            sb.append("        <list />\n");
            sb.append("      </option>\n");
            sb.append("      <option name=\"taskNames\">\n");
            sb.append("        <list>\n");
            sb.append("          <option value=\"runClient\" />\n");
            sb.append("        </list>\n");
            sb.append("      </option>\n");
            sb.append("      <option name=\"vmOptions\" value=\"\" />\n");
            sb.append("    </ExternalSystemSettings>\n");
            sb.append("    <ExternalSystemDebugServerProcess>true</ExternalSystemDebugServerProcess>\n");
            sb.append("    <ExternalSystemReAttachDebugProcess>true</ExternalSystemReAttachDebugProcess>\n");
            sb.append("    <DebugAllEnabled>false</DebugAllEnabled>\n");
            sb.append("    <RunAsTest>false</RunAsTest>\n");
            sb.append("    <method v=\"2\" />\n");
            sb.append("  </configuration>\n");
        } else if (conf.getTargetJar() != null) {
            String portableJar = makePortable(conf.getTargetJar().getAbsolutePath(), rootDir);
            sb.append("  <configuration default=\"false\" name=\"Run with Remold\" type=\"JarApplication\">\n");
            sb.append("    <option name=\"JAR_PATH\" value=\"").append(xmlEscape(portableJar)).append("\" />\n");
            sb.append("    <option name=\"VM_PARAMETERS\" value=\"").append(xmlEscape(portableJvmArgs)).append("\" />\n");
            if (!portableAppArgs.isEmpty()) {
                sb.append("    <option name=\"PROGRAM_PARAMETERS\" value=\"").append(xmlEscape(portableAppArgs)).append("\" />\n");
            }
            sb.append("    <option name=\"WORKING_DIRECTORY\" value=\"$PROJECT_DIR$\" />\n");
            if (hasCustomJre) {
                sb.append("    <option name=\"ALTERNATIVE_JRE_PATH\" value=\"").append(xmlEscape(jrePath)).append("\" />\n");
                sb.append("    <option name=\"ALTERNATIVE_JRE_PATH_ENABLED\" value=\"true\" />\n");
            }
            sb.append("    <method v=\"2\">\n");
            if ("idea".equals(conf.getBuildMode())) {
                sb.append("      <option name=\"Make\" enabled=\"true\" />\n");
            } else if (shouldAutoDeploy) {
                sb.append("      <option name=\"Gradle.BeforeRunTask\" enabled=\"true\" tasks=\"deployArtifact\" externalProjectPath=\"$PROJECT_DIR$\" />\n");
            } else {
                sb.append("      <option name=\"Gradle.BeforeRunTask\" enabled=\"true\" tasks=\"classes\" externalProjectPath=\"$PROJECT_DIR$\" />\n");
            }
            sb.append("    </method>\n");
            sb.append("  </configuration>\n");
        } else {
            String moduleName = projectName + ".main";
            sb.append("  <configuration default=\"false\" name=\"Run with Remold\" type=\"Application\" factoryName=\"Application\">\n");
            sb.append("    <option name=\"MAIN_CLASS_NAME\" value=\"").append(xmlEscape(conf.getMainClass() != null ? conf.getMainClass() : "")).append("\" />\n");
            sb.append("    <module name=\"").append(xmlEscape(moduleName)).append("\" />\n");
            sb.append("    <option name=\"VM_PARAMETERS\" value=\"").append(xmlEscape(portableJvmArgs)).append("\" />\n");
            if (!portableAppArgs.isEmpty()) {
                sb.append("    <option name=\"PROGRAM_PARAMETERS\" value=\"").append(xmlEscape(portableAppArgs)).append("\" />\n");
            }
            sb.append("    <option name=\"WORKING_DIRECTORY\" value=\"$PROJECT_DIR$\" />\n");
            if (hasCustomJre) {
                sb.append("    <option name=\"ALTERNATIVE_JRE_PATH\" value=\"").append(xmlEscape(jrePath)).append("\" />\n");
                sb.append("    <option name=\"ALTERNATIVE_JRE_PATH_ENABLED\" value=\"true\" />\n");
            }
            sb.append("    <method v=\"2\">\n");
            if ("idea".equals(conf.getBuildMode())) {
                sb.append("      <option name=\"Make\" enabled=\"true\" />\n");
            } else if (shouldAutoDeploy) {
                sb.append("      <option name=\"Gradle.BeforeRunTask\" enabled=\"true\" tasks=\"deployArtifact\" externalProjectPath=\"$PROJECT_DIR$\" />\n");
            } else {
                sb.append("      <option name=\"Gradle.BeforeRunTask\" enabled=\"true\" tasks=\"classes\" externalProjectPath=\"$PROJECT_DIR$\" />\n");
            }
            sb.append("    </method>\n");
            sb.append("  </configuration>\n");
        }
        sb.append("</component>\n");

        boolean written = true;
        try {
            Files.write(xmlFile.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // A failed write must not be reported as a generated configuration: callers log the returned
            // path and tell the user the run configuration is ready.
            written = false;
            LOGGER.warn("[Remold] Failed to write " + xmlFile.getAbsolutePath() + ": " + e.getMessage());
        }

        syncLoomRunConfigs(rootDir, conf, ideaRunDir);
        return written ? xmlFile : null;
    }

    public static void syncLoomRunConfigs(Project project, RemoldResolvedConfig conf, File ideaRunDir) {
        syncLoomRunConfigs(project.getRootDir(), conf, ideaRunDir);
    }

    public static void syncLoomRunConfigs(File rootDir, RemoldResolvedConfig conf, File ideaRunDir) {
        String[] loomRunConfigs = new String[]{"Minecraft_Client.xml", "Minecraft_Server.xml"};
        Pattern vmParamPattern = Pattern.compile("<option name=\"VM_PARAMETERS\"(?: value=\"([^\"]*)\")?\\s*/>");
        Pattern vmOptionsPattern = Pattern.compile("<option name=\"vmOptions\"(?: value=\"([^\"]*)\")?\\s*/>");
        Pattern methodRegex = Pattern.compile("(?s)<method v=\"2\">.*?</method>|<method v=\"2\"\\s*/>");
        String expectedBeforeRunBlock = "    <method v=\"2\">\n      <option name=\"Make\" enabled=\"true\" />\n    </method>";

        for (String configName : loomRunConfigs) {
            File configFile = new File(ideaRunDir, configName);
            if (!configFile.isFile()) continue;

            try {
                String content = new String(Files.readAllBytes(configFile.toPath()), StandardCharsets.UTF_8);
                boolean modified = false;

                // Loom writes Application-style configs (VM_PARAMETERS) and newer Gradle-style
                // configs (vmOptions inside ExternalSystemSettings); support both.
                Matcher match = vmParamPattern.matcher(content);
                boolean isVmParameters = match.find();
                String optionName = "VM_PARAMETERS";
                if (!isVmParameters) {
                    match = vmOptionsPattern.matcher(content);
                    if (!match.find()) {
                        match = null;
                    } else {
                        optionName = "vmOptions";
                    }
                }

                if (match != null) {
                    // The attribute text is XML-escaped: merge the decoded value, escape once on write.
                    String value = match.group(1);
                    List<String> existing = tokenize(value == null ? "" : xmlUnescape(value));
                    List<String> merged = mergeJvmArgs(rootDir, conf, existing);
                    if (!merged.equals(existing)) {
                        String updated = String.join(" ", merged);
                        content = content.replace(match.group(0),
                                "<option name=\"" + optionName + "\" value=\"" + xmlEscape(updated) + "\"/>");
                        modified = true;
                    }
                }

                // Only Application-style Loom configs carry a Make before-run step; Gradle-style
                // configs own their task list and must not be converted into Make.
                if (content.contains("type=\"Application\"")
                        && (content.contains("tasks=\"deployArtifact\"") || content.contains("tasks=\":classes\"")
                            || content.contains("tasks=\"classes\"")
                            || !content.contains("<option name=\"Make\" enabled=\"true\" />"))) {
                    Matcher mm = methodRegex.matcher(content);
                    if (mm.find()) {
                        content = mm.replaceFirst(Matcher.quoteReplacement(expectedBeforeRunBlock));
                        modified = true;
                    }
                }

                if (modified) {
                    Files.write(configFile.toPath(), content.getBytes(StandardCharsets.UTF_8));
                    LOGGER.lifecycle("[Remold] Automatically synchronized Remold parameters into " + configName);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static final String[] SINGLE_VALUE_PREFIXES = {
            "-Dremold.plugin.jars=", "-Dremold.plugins=", "-Dremold.build_mode=", "-Dfabric.classPathGroups="
    };

    private static final Set<String> PAIRED_OPTIONS = Set.of(
            "--add-opens", "--add-exports", "--add-reads", "--add-modules", "--patch-module");

    /**
     * Merge the Remold JVM arguments into the tokens of an IDE VM-options string, staying duplicate-free.
     * Tokens that are not replaced keep their original quoting.
     */
    private static List<String> mergeJvmArgs(File rootDir, RemoldResolvedConfig conf, List<String> existing) {
        List<String> tokens = new ArrayList<>(existing);
        List<String> args = conf.getJvmArgs();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (isRemoldAgent(arg)) {
                replaceTokens(tokens, IdeaRunConfigGenerator::isRemoldAgent, quotePortable(arg, rootDir));
                continue;
            }
            String prefix = singleValuePrefix(arg);
            if (prefix != null) {
                replaceTokens(tokens, value -> value.startsWith(prefix), quotePortable(arg, rootDir));
                continue;
            }
            PairedOption wanted = pairedOption(args, i);
            if (wanted != null) {
                // Both --flag=value and --flag value denote the same setting.
                String key = makePortable(wanted.key(), rootDir);
                if (!deduplicatePairedOption(tokens, key, rootDir)) {
                    for (int j = 0; j < wanted.width(); j++) {
                        tokens.add(quotePortable(args.get(i + j), rootDir));
                    }
                }
                i += wanted.width() - 1;
                continue;
            }
            String portableArg = makePortableArgument(arg, rootDir);
            if (tokens.stream().noneMatch(token -> makePortableArgument(unquote(token), rootDir).equals(portableArg))) {
                tokens.add(quotePortable(arg, rootDir));
            }
        }
        return tokens;
    }

    private record PairedOption(String key, int width) {}

    /** A canonical comparison key, without changing how the option is spelled on disk. */
    private static PairedOption pairedOption(List<String> args, int i) {
        String arg = args.get(i);
        int equals = arg.indexOf('=');
        if (equals >= 0 && PAIRED_OPTIONS.contains(arg.substring(0, equals))) {
            return new PairedOption(arg, 1);
        }
        // Do not consume the next flag as a value for an incomplete option.
        if (PAIRED_OPTIONS.contains(arg) && i + 1 < args.size() && !args.get(i + 1).startsWith("-")) {
            return new PairedOption(arg + "=" + args.get(i + 1), 2);
        }
        return null;
    }

    private static boolean deduplicatePairedOption(List<String> tokens, String key, File rootDir) {
        List<String> decoded = new ArrayList<>(tokens.size());
        for (String token : tokens) decoded.add(unquote(token));
        boolean found = false;
        for (int i = 0; i < decoded.size();) {
            PairedOption present = pairedOption(decoded, i);
            if (present == null) {
                i++;
            } else if (makePortable(present.key(), rootDir).equals(key)) {
                if (found) {
                    tokens.subList(i, i + present.width()).clear();
                    decoded.subList(i, i + present.width()).clear();
                } else {
                    found = true;
                    i += present.width();
                }
            } else {
                i += present.width();
            }
        }
        return found;
    }

    private static boolean isRemoldAgent(String arg) {
        return arg.startsWith("-javaagent:") && arg.contains("remold-agent.jar");
    }

    private static String singleValuePrefix(String arg) {
        for (String prefix : SINGLE_VALUE_PREFIXES) {
            if (arg.startsWith(prefix)) return prefix;
        }
        return null;
    }

    /** Replace the first matching token in place (or append), dropping any further matches. */
    private static void replaceTokens(List<String> tokens, Predicate<String> matches, String replacement) {
        int at = -1;
        for (int i = 0; i < tokens.size(); i++) {
            if (!matches.test(unquote(tokens.get(i)))) continue;
            if (at < 0) {
                at = i;
                tokens.set(i, replacement);
            } else {
                tokens.remove(i--);
            }
        }
        if (at < 0) tokens.add(replacement);
    }

    private static String joinPortable(List<String> args, File rootDir) {
        List<String> quoted = new ArrayList<>(args.size());
        for (String arg : args) quoted.add(quotePortable(arg, rootDir));
        return String.join(" ", quoted);
    }

    /**
     * Portable form of {@code arg}, quoted according to the original text: whitespace hidden behind
     * {@code $PROJECT_DIR$} reappears once the IDE expands the macro.
     */
    private static String quotePortable(String arg, File rootDir) {
        String portable = makePortableArgument(arg, rootDir);
        boolean hasSpace = arg.chars().anyMatch(Character::isWhitespace);
        return hasSpace && quoteArg(portable).equals(portable) ? "\"" + portable + "\"" : quoteArg(portable);
    }

    /** Quote an argument for an IDEA parameters string, which splits on unquoted whitespace. */
    static String quoteArg(String arg) {
        boolean needsQuotes = arg.isEmpty()
                || arg.indexOf('"') >= 0
                || arg.chars().anyMatch(Character::isWhitespace);
        return needsQuotes ? "\"" + arg.replace("\"", "\\\"") + "\"" : arg;
    }

    /** Split a parameters string on unquoted whitespace, keeping each token's raw text. */
    static List<String> tokenize(String params) {
        List<String> tokens = new ArrayList<>();
        Matcher matcher = TOKEN.matcher(params);
        while (matcher.find()) tokens.add(matcher.group());
        return tokens;
    }

    private static String unquote(String token) {
        return UNESCAPED_QUOTE.matcher(token).replaceAll("").replace("\\\"", "\"");
    }

    private static final Pattern TOKEN = Pattern.compile(
            "(?:\\\\\"|\"(?:\\\\\"|[^\"])*\"?|[^\\s\"])+");
    private static final Pattern UNESCAPED_QUOTE = Pattern.compile("(?<!\\\\)\"");
    private static final Pattern XML_ENTITY = Pattern.compile("&(quot|apos|lt|gt|amp|#[0-9]+|#x[0-9a-fA-F]+);");

    static String xmlUnescape(String s) {
        return XML_ENTITY.matcher(s).replaceAll(result -> {
            String name = result.group(1);
            String decoded = switch (name) {
                case "quot" -> "\"";
                case "apos" -> "'";
                case "lt" -> "<";
                case "gt" -> ">";
                case "amp" -> "&";
                default -> Character.toString(name.startsWith("#x")
                        ? Integer.parseInt(name.substring(2), 16)
                        : Integer.parseInt(name.substring(1)));
            };
            return Matcher.quoteReplacement(decoded);
        });
    }

    public static String xmlEscape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                // XML attribute normalization rewrites literal tabs/newlines to spaces.
                .replace("\t", "&#9;")
                .replace("\n", "&#10;")
                .replace("\r", "&#13;");
    }

    /** JVM/program arguments may contain literal backslashes, not just file paths. */
    static String makePortableArgument(String arg, File rootDir) {
        boolean windows = File.separatorChar == '\\';
        String root = rootDir.getAbsolutePath();
        String comparableArg = windows ? arg.replace('\\', '/') : arg;
        String comparableRoot = trimTrailingSlash(windows ? root.replace('\\', '/') : root);
        if (comparableRoot.isEmpty()) return arg;
        StringBuilder result = new StringBuilder(arg.length());
        int start = 0;
        for (int i = 0; i <= comparableArg.length() - comparableRoot.length();) {
            if (isPathBoundaryBefore(comparableArg, i)
                    && comparableArg.regionMatches(windows, i, comparableRoot, 0, comparableRoot.length())
                    && isPathBoundaryAfter(comparableArg, i + comparableRoot.length())) {
                result.append(arg, start, i).append("$PROJECT_DIR$");
                i += comparableRoot.length();
                start = i;
            } else {
                i++;
            }
        }
        return result.append(arg, start, arg.length()).toString();
    }

    public static String makePortable(String p, File rootDir) {
        if (p == null) return "";
        String rootPath = trimTrailingSlash(rootDir.getAbsolutePath().replace('\\', '/'));
        String norm = p.replace('\\', '/');
        if (rootPath.isEmpty()) return norm;
        // 不能拿 toLowerCase() 副本上的下标去切原串：小写折叠会改变长度（如 U+0130 → 两个码元），
        // 下标会错位；regionMatches 保留原索引；仅在 Windows 上忽略大小写。
        StringBuilder result = new StringBuilder(norm.length());
        int start = 0;
        int scan = 0;
        while (scan <= norm.length() - rootPath.length()) {
            if (!isPathBoundaryBefore(norm, scan)
                    || !norm.regionMatches(File.separatorChar == '\\', scan, rootPath, 0, rootPath.length())
                    || !isPathBoundaryAfter(norm, scan + rootPath.length())) {
                scan++;
                continue;
            }
            result.append(norm, start, scan).append("$PROJECT_DIR$");
            scan += rootPath.length();
            start = scan;
        }
        return result.append(norm, start, norm.length()).toString();
    }

    private static String trimTrailingSlash(String path) {
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') {
            end--;
        }
        return end == path.length() ? path : path.substring(0, end);
    }

    private static boolean isPathBoundaryBefore(String text, int index) {
        if (index <= 0) return true;
        char prev = text.charAt(index - 1);
        return prev == ':' || prev == '=' || prev == ';' || prev == ','
                || prev == '"' || prev == '\'' || Character.isWhitespace(prev);
    }

    private static boolean isPathBoundaryAfter(String text, int afterEnd) {
        if (afterEnd >= text.length()) return true;
        char next = text.charAt(afterEnd);
        return next == '/' || next == '\\' || next == File.pathSeparatorChar
                || next == ':' || next == ';' || next == ','
                || next == '"' || next == '\'' || Character.isWhitespace(next);
    }
}
