package io.github.ihope1.remold.gradle;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.file.FileCollection;
import org.gradle.api.plugins.JavaApplication;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;

/**
 * Resolves and caches runtime configurations, JBR paths, agents, plugins, and watch paths.
 */
public final class RemoldConfigResolver {

    private RemoldResolvedConfig cachedConfig;
    private RemoldResolvedConfig cachedAttachConfig;
    private RemoldResolvedConfig cachedDeferredConfig;
    private RemoldResolvedConfig cachedDeferredAttachConfig;

    public synchronized RemoldResolvedConfig resolve(Project project, RemoldExtension ext) {
        return resolveInternal(project, ext, true, true);
    }

    public synchronized RemoldResolvedConfig resolveForAttach(Project project, RemoldExtension ext) {
        if (cachedConfig != null) {
            return cachedConfig;
        }
        return resolveInternal(project, ext, false, true);
    }

    synchronized RemoldResolvedConfig resolveDeferredSync(Project project, RemoldExtension ext, boolean requireLaunchTarget) {
        if (!requireLaunchTarget && cachedDeferredConfig != null) {
            return cachedDeferredConfig;
        }
        return resolveInternal(project, ext, requireLaunchTarget, false);
    }

    private RemoldResolvedConfig resolveInternal(
            Project project,
            RemoldExtension ext,
            boolean requireLaunchTarget,
            boolean syncLocal) {
        if (syncLocal) {
            if (requireLaunchTarget && cachedConfig != null) return cachedConfig;
            if (!requireLaunchTarget && cachedAttachConfig != null) return cachedAttachConfig;
        } else {
            if (requireLaunchTarget && cachedDeferredConfig != null) return cachedDeferredConfig;
            if (!requireLaunchTarget && cachedDeferredAttachConfig != null) return cachedDeferredAttachConfig;
        }

        // 0. Resolve target JAR (if configured, enters pure JAR mode)
        Object jarProp = ext.getJar();
        if (jarProp == null) jarProp = project.findProperty("remold.jar");
        if (jarProp == null) jarProp = project.findProperty("remoldJar");

        File targetJar = null;
        if (jarProp != null) {
            targetJar = project.file(jarProp);
            if (!targetJar.exists()) {
                project.getLogger().warn("[Remold] Notice: Target launch JAR does not exist yet: " + targetJar.getAbsolutePath() + " (can be ignored if not running immediately)");
            }
        }

        // 1. Resolve mainClass
        String main = ext.getMainClass();
        if (main == null && project.findProperty("remold.mainClass") != null) {
            main = String.valueOf(project.findProperty("remold.mainClass"));
        }
        if (main == null && project.findProperty("remoldMainClass") != null) {
            main = String.valueOf(project.findProperty("remoldMainClass"));
        }
        if (main == null) {
            JavaApplication app = (JavaApplication) project.getExtensions().findByName("application");
            if (app != null && app.getMainClass().isPresent()) {
                main = app.getMainClass().get();
            }
        }
        if (main == null && project.findProperty("mainClassName") != null) {
            main = String.valueOf(project.findProperty("mainClassName"));
        }

        if (main == null && targetJar != null && targetJar.exists()) {
            try (JarFile jf = new JarFile(targetJar)) {
                if (jf.getManifest() != null && jf.getManifest().getMainAttributes() != null) {
                    main = jf.getManifest().getMainAttributes().getValue("Main-Class");
                }
            } catch (Exception ignored) {
            }
        }

        if (main == null && requireLaunchTarget) {
            if (targetJar != null && targetJar.exists()) {
                throw new GradleException("[Remold] Could not read Main-Class from MANIFEST.MF of " + targetJar.getName() + ". Please specify it explicitly via remold { mainClass = \"...\" }.");
            } else if (targetJar != null) {
                main = "unknown.MainClass";
            } else if (project.getPlugins().hasPlugin("fabric-loom") || project.getExtensions().findByName("loom") != null) {
                main = "net.fabricmc.loader.impl.launch.knot.KnotClient";
            } else {
                throw new GradleException("[Remold] Neither mainClass nor jar is configured. Please specify via remold { mainClass = \"...\" }, remold { jar = \"...\" }, or gradle.properties.");
            }
        }

        // 2. Resolve executable and JRE home
        String[] execAndHome = resolveExecutableAndHome(project, ext);
        String execPath = execAndHome[0];
        String execHome = execAndHome[1];

        // 3. Resolve version and agent jar
        File localRemoldDir = new File(project.getRootDir(), ".gradle/remold");
        String ver = ext.getVersion();
        if (ver == null && project.findProperty("remold.version") != null) {
            ver = String.valueOf(project.findProperty("remold.version"));
        }
        if (ver == null && project.findProperty("remoldVersion") != null) {
            ver = String.valueOf(project.findProperty("remoldVersion"));
        }
        if (ver == null && project.getRootProject().hasProperty("remoldVersion")) {
            ver = String.valueOf(project.getRootProject().property("remoldVersion"));
        }
        final boolean versionConfigured = ver != null;

        File agentFile = null;
        String explicitAgent = ext.getAgentJar();
        if (explicitAgent == null && project.findProperty("remold.agentJar") != null) {
            explicitAgent = String.valueOf(project.findProperty("remold.agentJar"));
        }
        if (explicitAgent != null) {
            agentFile = project.file(explicitAgent);
        }
        final boolean explicitAgentConfigured = explicitAgent != null;

        if (agentFile == null || !agentFile.exists()) {
            List<File> candidates = Arrays.asList(
                    project.file("libs/remold-agent.jar"),
                    project.file("remold-agent.jar"),
                    project.getRootProject().file("core/build/libs/remold-agent.jar"),
                    project.getRootProject().file("../core/build/libs/remold-agent.jar"),
                    new File(localRemoldDir, "remold-agent.jar")
            );
            for (File c : candidates) {
                if (c.exists()) {
                    agentFile = c;
                    break;
                }
            }
        }

        // 3b. The configured version (gradle.properties / remold { version }) is the source of truth.
        // If an auto-discovered local agent jar declares a different version, do not run it: clear it
        // and let the resolution below fetch/cache the configured release, then sync that file over
        // .gradle/remold/remold-agent.jar. An explicitly configured remold { agentJar } is the user's
        // explicit choice and is never replaced — only warned about.
        String localAgentVersion = readAgentVersion(agentFile);
        if (versionConfigured && localAgentVersion == null && agentFile != null && agentFile.exists()) {
            project.getLogger().info("[Remold] " + agentFile.getName() + " carries no version metadata;"
                    + " cannot verify it against remold.version=" + ver + " (rebuild the agent to embed it).");
        }
        if (shouldRefreshAgent(versionConfigured, ver, localAgentVersion)) {
            if (explicitAgentConfigured) {
                project.getLogger().warn("[Remold] remold { agentJar } declares version " + localAgentVersion
                        + " but remold.version=" + ver + "; using the explicit jar as requested. Align"
                        + " remoldVersion or pass a matching agentJar to avoid runtime version skew.");
            } else {
                project.getLogger().lifecycle("[Remold] Local agent jar " + agentFile.getAbsolutePath()
                        + " declares version " + localAgentVersion + " but remold.version=" + ver
                        + "; refreshing to the configured version. (Replace or delete the stale local copy"
                        + " to silence this.)");
                agentFile = null;
            }
        }

        if (agentFile == null && !versionConfigured) {
            throw new GradleException("[Remold] Remold version is not configured! Please specify via remold { version = \"...\" } or gradle.properties (remold.version=...).");
        }

        if (agentFile == null || !agentFile.exists()) {
            File cacheDir = new File(project.getGradle().getGradleUserHomeDir(), "caches/remold");
            File cachedJar = new File(cacheDir, "remold-agent-" + ver + ".jar");

            if (isCompleteJar(cachedJar)) {
                agentFile = cachedJar;
            } else {
                // JitPack（以及本仓库 mavenLocal 的 jitpack publication）的坐标带 v 前缀：
                // 只试裸版本号会无条件落空，把用户推到"下载 release jar"那条更旧的回退路径上。
                // 两种写法都试，带前缀优先。
                List<String> coreCoordinates = Arrays.asList(
                        "com.github.I-hope1.Remold:core:v" + normalizeVersion(ver),
                        "com.github.I-hope1.Remold:core:" + ver);
                for (String coordinate : coreCoordinates) {
                    agentFile = resolveViaDetachedConfiguration(project, coordinate);
                    if (agentFile != null && agentFile.exists()) break;
                    agentFile = resolveViaDetachedConfiguration(project, coordinate + ":all");
                    if (agentFile != null && agentFile.exists()) break;
                    agentFile = null;
                }
                if (agentFile == null || !agentFile.exists()) {
                    project.getLogger().lifecycle("[Remold] Local agent jar not found; downloading remold-agent.jar (version: " + ver + ")...");
                    List<String> downloadUrls = agentDownloadUrls(ver);
                    cacheDir.mkdirs();
                    for (String url : downloadUrls) {
                        if (downloadRemoteJar(url, cachedJar)) {
                            agentFile = cachedJar;
                            project.getLogger().lifecycle("[Remold] Agent jar ready: " + cachedJar.getAbsolutePath());
                            break;
                        }
                    }
                }
            }
        }

        if (agentFile == null || !agentFile.exists()) {
            throw new GradleException(
                    "[Remold] remold-agent.jar was not found and could not be downloaded automatically (target version: " + ver + ")!\n" +
                    "Please check your network connection or specify a valid version in remold { version = \"...\" },\n" +
                    "or specify a local file explicitly in remold { agentJar = \"/path/to/remold-agent.jar\" }."
            );
        }

        // 3c. Post-resolution verification: whatever the resolver picked (cache / JitPack / release
        // download) must actually be the configured release. Skipped for an explicit agentJar, which
        // was already warned about above (user intent wins). Unknown metadata (pre-versioning jars)
        // cannot be checked and is left to the loud mismatch warning above.
        String resolvedAgentVersion = readAgentVersion(agentFile);
        if (versionConfigured && !explicitAgentConfigured && resolvedAgentVersion != null
                && !sameVersion(ver, resolvedAgentVersion)) {
            throw new GradleException("[Remold] Resolved agent jar " + agentFile.getAbsolutePath()
                    + " declares version " + resolvedAgentVersion + " but remold.version=" + ver
                    + ". Refusing to launch a mismatched agent. Delete the cache/repository copy"
                    + " (or align remoldVersion) and retry.");
        }
        if (!versionConfigured && resolvedAgentVersion != null) {
            ver = resolvedAgentVersion;
            project.getLogger().lifecycle("[Remold] Agent version " + resolvedAgentVersion + " read from "
                    + agentFile.getName() + " (remold.version not configured; using it for plugin resolution)");
        } else if (versionConfigured && resolvedAgentVersion != null) {
            project.getLogger().info("[Remold] Agent version confirmed: " + resolvedAgentVersion);
        }

        // 3d. Structural check: the version label is not enough. A jar published under the same
        // version can be structurally older (legacy entry point, missing API) — the exact case that
        // used to produce a false green: hot swap reported success while reflective entry points
        // threw NoSuchMethodException. Fail loudly and say how to point the build at the right jar.
        List<String> structuralProblems = RemoldAgentJarCheck.problems(agentFile);
        if (!structuralProblems.isEmpty()) {
            String checkMode = agentJarCheckMode(project);
            String message = RemoldAgentJarCheck.failureMessage(agentFile, structuralProblems, ver);
            if ("warn".equals(checkMode)) {
                project.getLogger().warn(message);
            } else if ("off".equals(checkMode)) {
                project.getLogger().info("[Remold] Agent jar structural check disabled"
                        + " (remold.agentJarCheck=off): " + structuralProblems);
            } else {
                throw new GradleException("[Remold] " + message);
            }
        }

        Map<File, File> pendingSyncs = new LinkedHashMap<>();
        File localAgentTarget = new File(localRemoldDir, "remold-agent.jar");
        File safeAgent = syncOrPlan(agentFile, localAgentTarget, syncLocal, pendingSyncs);

        // 4. Derive compilation outputs and resources watch paths
        String buildMode = resolveBuildMode(project, ext);
        SourceSetContainer sourceSets = (SourceSetContainer) project.getExtensions().getByName("sourceSets");
        SourceSet mainSourceSet = sourceSets.getByName("main");
        Set<File> classesDirs = mainSourceSet.getOutput().getClassesDirs().getFiles();
        Set<File> resourceDirs = mainSourceSet.getResources().getSrcDirs();
        File assetsDir = new File(project.getProjectDir(), "assets");
        File outResourceDir = mainSourceSet.getOutput().getResourcesDir();

        Set<File> allCandidateDirs = new LinkedHashSet<>();
        Set<File> declaredDirs = new LinkedHashSet<>();
        if ("idea".equals(buildMode)) {
            File ideaOutDir = new File(project.getProjectDir(), "out/production");
            boolean foundModuleOut = false;
            if (ideaOutDir.isDirectory()) {
                File[] subs = ideaOutDir.listFiles(File::isDirectory);
                if (subs != null) {
                    for (File sub : subs) {
                        allCandidateDirs.add(sub);
                        foundModuleOut = true;
                    }
                }
            }
            if (!foundModuleOut) {
                allCandidateDirs.add(ideaOutDir);
            }
        } else if ("auto".equals(buildMode)) {
            declaredDirs.addAll(classesDirs);
            File ideaOutDir = new File(project.getProjectDir(), "out/production");
            if (ideaOutDir.isDirectory()) {
                File[] subs = ideaOutDir.listFiles(File::isDirectory);
                boolean foundSub = false;
                if (subs != null) {
                    for (File sub : subs) {
                        allCandidateDirs.add(sub);
                        foundSub = true;
                    }
                }
                if (!foundSub) {
                    allCandidateDirs.add(ideaOutDir);
                }
            }
        } else {
            declaredDirs.addAll(classesDirs);
        }

        boolean hasExistingResourceSrc = false;
        for (File resDir : resourceDirs) {
            allCandidateDirs.add(resDir);
            if (resDir.exists()) {
                hasExistingResourceSrc = true;
            }
        }
        if (assetsDir.exists()) allCandidateDirs.add(assetsDir);
        if (outResourceDir != null && hasExistingResourceSrc) {
            declaredDirs.add(outResourceDir);
        }
        // watchDirs may arrive as File or as a path string (script-plugin syntax); project.file handles both.
        for (Object watchDir : ext.getWatchDirs()) {
            if (watchDir != null) declaredDirs.add(project.file(watchDir));
        }

        List<File> allWatchDirs = new ArrayList<>();
        for (File dir : declaredDirs) {
            if (!allWatchDirs.contains(dir)) {
                allWatchDirs.add(dir);
            }
        }
        for (File dir : allCandidateDirs) {
            if (dir.exists() && !allWatchDirs.contains(dir)) {
                allWatchDirs.add(dir);
            }
        }

        StringBuilder watchPathBuilder = new StringBuilder();
        for (File dir : allWatchDirs) {
            if (watchPathBuilder.length() > 0) watchPathBuilder.append(File.pathSeparator);
            watchPathBuilder.append(dir.getAbsolutePath());
        }
        String watchPath = watchPathBuilder.toString();

        // 5. Assemble JVM arguments
        List<String> jvmArgs = new ArrayList<>();
        jvmArgs.add("-XX:+IgnoreUnrecognizedVMOptions");
        jvmArgs.add("-XX:+AllowEnhancedClassRedefinition");
        jvmArgs.add("-javaagent:" + safeAgent.getAbsolutePath() + "=" + watchPath);
        // 不再注入 --add-exports / --add-opens：agent 在 premain 与插件初始化时用
        // Instrumentation.redefineModule（+ EVERYONE_MODULE 兜底）自举打开 java.base 的 9 个内部包，
        // 见 core/src/remold/ModuleOpener。这里只保留 Java 24+ 对受限本地方法（JVMTI 原生库）的授权，
        // 旧 JDK 会以 -XX:+IgnoreUnrecognizedVMOptions 忽略它。
        jvmArgs.add("--enable-native-access=ALL-UNNAMED");

        if (ext.isDebug() || "true".equalsIgnoreCase(System.getProperty("remold.debug"))) {
            int port = ext.getDebugPort();
            jvmArgs.add("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:" + port);
            project.getLogger().lifecycle("[Remold] JDWP debugging enabled, listening on localhost: 127.0.0.1:" + port);
        }

        jvmArgs.addAll(ext.getExtraJvmArgs());
        jvmArgs.add("-Dremold.build_mode=" + buildMode);
        addAgentProperties(project, ext, jvmArgs);
        if (isBuildTriggerEnabled(project, ext)) {
            jvmArgs.add("-Dremold.agent.build_trigger_file="
                    + buildTriggerMarkerFile(project).getAbsolutePath());
        }

        if (project.getPlugins().hasPlugin("fabric-loom") || project.getExtensions().findByName("loom") != null || usesMixinEcosystem(project)) {
            File ideaClasses = new File(project.getProjectDir(), "out/production/classes");
            File ideaResources = new File(project.getProjectDir(), "out/production/resources");
            List<String> groupsList = new ArrayList<>();
            groupsList.add(ideaClasses.getAbsolutePath() + File.pathSeparator + ideaResources.getAbsolutePath());
            if (!classesDirs.isEmpty() && outResourceDir != null) {
                StringBuilder grp = new StringBuilder();
                for (File cd : classesDirs) {
                    if (grp.length() > 0) grp.append(File.pathSeparator);
                    grp.append(cd.getAbsolutePath());
                }
                grp.append(File.pathSeparator).append(outResourceDir.getAbsolutePath());
                groupsList.add(grp.toString());
            }
            String groupSep = File.pathSeparator + File.pathSeparator;
            jvmArgs.add("-Dfabric.classPathGroups=" + String.join(groupSep, groupsList));
        }

        // 6. Resolve plugins (e.g., arc, mixin, forge)
        List<String> requestedPlugins = new ArrayList<>();
        for (String p : ext.getPlugins()) {
            String trimmed = p.trim();
            if (!trimmed.isEmpty() && !requestedPlugins.contains(trimmed)) {
                requestedPlugins.add(trimmed);
            }
        }
        Object pluginProps = project.findProperty("remold.plugins");
        if (pluginProps == null) pluginProps = project.findProperty("remoldPlugins");
        if (pluginProps != null && !String.valueOf(pluginProps).trim().isEmpty()) {
            for (String p : String.valueOf(pluginProps).split("[,;]")) {
                String trimmed = p.trim();
                if (!trimmed.isEmpty() && !requestedPlugins.contains(trimmed)) {
                    requestedPlugins.add(trimmed);
                }
            }
        }

        boolean autoMixin = project.findProperty("remold.autoMixin") == null
                || Boolean.parseBoolean(String.valueOf(project.findProperty("remold.autoMixin")));
        if (autoMixin && !containsIgnoreCase(requestedPlugins, "mixin") && usesMixinEcosystem(project)) {
            requestedPlugins.add("mixin");
        }

        boolean autoForge = project.findProperty("remold.autoForge") == null
                || Boolean.parseBoolean(String.valueOf(project.findProperty("remold.autoForge")));
        if (autoForge && !containsIgnoreCase(requestedPlugins, "forge") && !containsIgnoreCase(requestedPlugins, "neoforge") && usesForgeEcosystem(project)) {
            requestedPlugins.add("forge");
        }

        boolean autoFabric = project.findProperty("remold.autoFabric") == null
                || Boolean.parseBoolean(String.valueOf(project.findProperty("remold.autoFabric")));
        if (autoFabric && !containsIgnoreCase(requestedPlugins, "fabric") && usesFabricEcosystem(project)) {
            requestedPlugins.add("fabric");
        }
        boolean autoMcToast = project.findProperty("remold.autoMcToast") == null
                || Boolean.parseBoolean(String.valueOf(project.findProperty("remold.autoMcToast")));
        if (autoMcToast && !containsIgnoreCase(requestedPlugins, "mc-toast")
                && (usesFabricEcosystem(project) || usesForgeEcosystem(project))) {
            requestedPlugins.add("mc-toast");
        }

        List<File> pluginJars = new ArrayList<>();
        for (Object explicit : ext.getPluginJars()) {
            File f = project.file(explicit);
            if (f.exists()) {
                pluginJars.add(syncOrPlan(f, new File(localRemoldDir, "plugins/" + f.getName()), syncLocal, pendingSyncs));
            } else {
                project.getLogger().warn("[Remold] Specified plugin jar does not exist: " + f.getAbsolutePath());
            }
        }

        if (!requestedPlugins.isEmpty()) {
            for (String pluginName : requestedPlugins) {
                String targetModule = pluginName.equalsIgnoreCase("neoforge") ? "forge" : pluginName;
                boolean alreadyProvided = false;
                for (File pj : pluginJars) {
                    if (pj.getName().contains("remold-plugin-" + targetModule) || pj.getName().contains("plugin-" + targetModule)) {
                        alreadyProvided = true;
                        break;
                    }
                }
                if (alreadyProvided) continue;

                File resolvedPluginJar = resolvePluginJar(project, targetModule, ver);
                if (resolvedPluginJar != null && resolvedPluginJar.exists()) {
                    File destPlugin = new File(localRemoldDir, "plugins/" + resolvedPluginJar.getName());
                    pluginJars.add(syncOrPlan(resolvedPluginJar, destPlugin, syncLocal, pendingSyncs));
                } else {
                    project.getLogger().warn("[Remold] Plugin remold-plugin-" + targetModule + " jar not found; can be ignored if embedded or not required.");
                }
            }

            jvmArgs.add("-Dremold.plugins=" + String.join(",", requestedPlugins));
        }

        if (!pluginJars.isEmpty()) {
            StringBuilder pjBuilder = new StringBuilder();
            for (File pj : pluginJars) {
                if (pjBuilder.length() > 0) pjBuilder.append(File.pathSeparator);
                pjBuilder.append(pj.getAbsolutePath());
            }
            jvmArgs.add("-Dremold.plugin.jars=" + pjBuilder.toString());
        }

        FileCollection runtimeClasspath = targetJar != null
                ? project.files(targetJar)
                : mainSourceSet.getRuntimeClasspath();

        List<String> appArgs = new ArrayList<>();
        for (Object arg : ext.getArgs()) {
            if (arg != null) appArgs.add(arg.toString());
        }

        RemoldResolvedConfig resolved = new RemoldResolvedConfig(
                main,
                execPath,
                execHome,
                safeAgent,
                allWatchDirs,
                watchPath,
                jvmArgs,
                appArgs,
                runtimeClasspath,
                targetJar,
                buildMode,
                pendingSyncs
        );
        if (syncLocal) {
            if (requireLaunchTarget) cachedConfig = resolved;
            else cachedAttachConfig = resolved;
        } else {
            if (requireLaunchTarget) cachedDeferredConfig = resolved;
            else cachedDeferredAttachConfig = resolved;
        }
        return resolved;
    }

    public synchronized void clearCache() {
        this.cachedConfig = null;
        this.cachedAttachConfig = null;
        this.cachedDeferredConfig = null;
        this.cachedDeferredAttachConfig = null;
    }

    private static File syncOrPlan(File src, File dest, boolean syncLocal, Map<File, File> pendingSyncs) {
        if (syncLocal) {
            return syncIntoLocalRemold(src, dest);
        }
        if (src == null) return dest;
        try {
            if (src.getCanonicalPath().equals(dest.getCanonicalPath())) {
                return src;
            }
        } catch (Exception ignored) {
        }
        pendingSyncs.put(src, dest);
        return dest;
    }

    public static void syncAll(Map<File, File> pendingSyncs) {
        if (pendingSyncs == null || pendingSyncs.isEmpty()) return;
        for (Map.Entry<File, File> entry : pendingSyncs.entrySet()) {
            syncIntoLocalRemold(entry.getKey(), entry.getValue());
        }
    }

    public static String[] resolveExecutableAndHome(Project project, RemoldExtension ext) {
        boolean isWin = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        String execPath = new File(System.getProperty("java.home"), isWin ? "bin/java.exe" : "bin/java").getAbsolutePath();
        String execHome = toJreHome(System.getProperty("java.home"), isWin);
        if (!new File(execPath).exists()) {
            execPath = "java";
            execHome = "";
        }

        String jbr = ext.getJbrPath();
        if (jbr == null && project.findProperty("remold.jbr") != null) {
            jbr = String.valueOf(project.findProperty("remold.jbr"));
        }
        if (jbr == null && project.findProperty("jbr.home") != null) {
            jbr = String.valueOf(project.findProperty("jbr.home"));
        }
        if (jbr == null) {
            jbr = System.getenv("JBR_HOME");
        }
        if (jbr == null) {
            jbr = System.getProperty("jbr.home");
        }

        if (jbr != null && !jbr.trim().isEmpty()) {
            File jbrDir = new File(jbr);
            File javaBin = jbrDir.isFile() ? jbrDir : new File(jbrDir, isWin ? "bin/java.exe" : "bin/java");
            if (javaBin.exists()) {
                execPath = javaBin.getAbsolutePath();
                execHome = toJreHome(javaBin.getAbsolutePath(), isWin);
            } else {
                project.getLogger().warn("[Remold] Specified JBR path does not exist: " + jbr + ". Falling back to project SDK JVM.");
            }
        }
        return new String[]{execPath, execHome};
    }

    public static String toJreHome(String path, boolean isWin) {
        if (path == null || path.trim().isEmpty()) return "";
        File f = new File(path);
        if (f.isFile() || f.getName().equalsIgnoreCase("java") || f.getName().equalsIgnoreCase("java.exe")) {
            File bin = f.getParentFile();
            if (bin == null || !bin.getName().equalsIgnoreCase("bin")) return "";
            f = bin.getParentFile();
            if (f == null) return "";
        }
        if (f.getName().equalsIgnoreCase("jre")) {
            File parent = f.getParentFile();
            if (parent != null && new File(parent, isWin ? "bin/java.exe" : "bin/java").exists()) {
                f = parent;
            }
        }
        return f.isDirectory() ? f.getAbsolutePath() : "";
    }

    public static String resolveBuildMode(Project project, RemoldExtension ext) {
        String mode = ext.getBuildMode();
        if (mode == null && project.findProperty("remold.buildMode") != null) {
            mode = String.valueOf(project.findProperty("remold.buildMode"));
        }
        if (mode == null && project.findProperty("remold.build_mode") != null) {
            mode = String.valueOf(project.findProperty("remold.build_mode"));
        }
        if (mode == null && project.findProperty("remold.builder") != null) {
            mode = String.valueOf(project.findProperty("remold.builder"));
        }
        if (mode == null && project.findProperty("remoldBuildMode") != null) {
            mode = String.valueOf(project.findProperty("remoldBuildMode"));
        }
        if (mode == null || mode.trim().isEmpty() || "null".equals(mode)) {
            File gradleXml = new File(project.getRootDir(), ".idea/gradle.xml");
            if (gradleXml.isFile()) {
                try {
                    String content = new String(Files.readAllBytes(gradleXml.toPath()), StandardCharsets.UTF_8);
                    if (content.contains("name=\"delegatedBuild\" value=\"false\"")) {
                        return "idea";
                    }
                } catch (Throwable ignored) {
                }
            }
            mode = "auto";
        }
        return mode.trim().toLowerCase(Locale.ROOT);
    }

    public static File resolveDeployDir(Project project, RemoldExtension ext) {
        Object custom = ext.getDeployDir();
        if (custom == null) custom = ext.getModsDir();
        if (custom == null) custom = project.findProperty("remold.deployDir");
        if (custom == null) custom = project.findProperty("remold.modsDir");
        if (custom == null) custom = project.findProperty("remoldDeployDir");
        if (custom == null) custom = project.findProperty("remoldModsDir");
        return custom != null ? project.file(custom) : null;
    }

    /**
     * 判断当前工程是否属于基于散装类路径（Classpath-based）驱动的模组开发生态（如 Minecraft Fabric / Quilt / NeoForge / Forge）。
     * 在该生态中，运行期直接消费散装 .class，严禁在运行前执行 jar / remapJar 打包部署到 run/mods/。
     */
    public static boolean isClassBasedEnvironment(Project project) {
        if (project == null) return false;

        // 1. 插件 ID 判定
        String[] pluginIds = {
            "fabric-loom",
            "dev.architectury.loom",
            "org.quiltmc.loom",
            "net.neoforged.moddev",
            "net.neoforged.gradle.userdev",
            "net.minecraftforge.gradle",
            "gg.essential.multi-version"
        };
        for (String id : pluginIds) {
            if (project.getPlugins().hasPlugin(id)) {
                return true;
            }
        }

        // 2. 扩展对象（Extension）判定
        String[] extensionNames = {"loom", "minecraft", "neoForge"};
        for (String extName : extensionNames) {
            if (project.getExtensions().findByName(extName) != null) {
                return true;
            }
        }

        // 3. 核心任务特征判定（存在 runClient 且伴随 remapJar 或 jar）
        if (project.getTasks().findByName("runClient") != null) {
            if (project.getTasks().findByName("remapJar") != null || project.getTasks().findByName("jar") != null) {
                return true;
            }
        }

        return false;
    }

    public static boolean shouldAutoDeploy(Project project, RemoldExtension ext) {
        if (isClassBasedEnvironment(project)) {
            // 散装类生态下强制禁用 autoDeploy，防止向 run/mods 输出未混淆或已混淆 JAR 引发双源加载冲突与 Mixin 崩溃
            boolean explicitAutoDeploy = ext.getAutoDeploy() != null && ext.getAutoDeploy();
            Object prop = project.findProperty("remold.autoDeploy");
            if (prop != null && Boolean.parseBoolean(String.valueOf(prop))) {
                explicitAutoDeploy = true;
            }
            if (explicitAutoDeploy) {
                project.getLogger().warn("[Remold] [WARN] 'autoDeploy = true' is ignored in Minecraft/Loom environment. In-dev runs use loose classes; outputting JARs to run/mods causes namespace crashes and bytecode rollbacks.");
            }
            return false;
        }

        if (ext.getAutoDeploy() != null) {
            return ext.getAutoDeploy();
        }
        Object prop = project.findProperty("remold.autoDeploy");
        if (prop != null) {
            return Boolean.parseBoolean(String.valueOf(prop));
        }
        return resolveDeployDir(project, ext) != null;
    }

    private static File resolvePluginJar(Project project, String targetModule, String ver) {
        List<File> candidates = new ArrayList<>();
        if (ver != null) {
            candidates.add(project.getRootProject().file("plugin-" + targetModule + "/build/libs/remold-plugin-" + targetModule + "-" + ver + ".jar"));
        }
        candidates.add(project.getRootProject().file("plugin-" + targetModule + "/build/libs/remold-plugin-" + targetModule + ".jar"));
        if (ver != null) {
            candidates.add(project.getRootProject().file("../plugin-" + targetModule + "/build/libs/remold-plugin-" + targetModule + "-" + ver + ".jar"));
        }
        candidates.add(project.getRootProject().file("../plugin-" + targetModule + "/build/libs/remold-plugin-" + targetModule + ".jar"));

        try {
            File parent = project.getRootDir().getParentFile();
            if (parent != null && parent.isDirectory()) {
                File[] siblings = parent.listFiles();
                if (siblings != null) {
                    for (File sibling : siblings) {
                        if (sibling.isDirectory()) {
                            if (ver != null) {
                                candidates.add(new File(sibling, "plugin-" + targetModule + "/build/libs/remold-plugin-" + targetModule + "-" + ver + ".jar"));
                            }
                            candidates.add(new File(sibling, "plugin-" + targetModule + "/build/libs/remold-plugin-" + targetModule + ".jar"));
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        File downloadedPlugin = ver == null ? null : new File(project.getGradle().getGradleUserHomeDir(),
                "caches/remold/remold-plugin-" + targetModule + "-" + ver + ".jar");
        if (ver != null) {
            File m2Root = new File(System.getProperty("user.home"), ".m2/repository");
            String[] groupPaths = new String[]{"io/github/i-hope1/remold", "com/github/I-hope1/Remold"};
            for (String groupPath : groupPaths) {
                candidates.add(new File(m2Root, groupPath + "/plugin-" + targetModule + "/" + ver + "/plugin-" + targetModule + "-" + ver + ".jar"));
            }
            candidates.add(downloadedPlugin);
        }

        for (File c : candidates) {
            // 下载缓存可能残留半截文件（旧版本直接写最终路径），只复用结构完整的 jar。
            if (c.equals(downloadedPlugin) ? isCompleteJar(c) : c.exists()) return c;
        }

        if (ver != null) {
            List<String> pluginCoordinates = Arrays.asList(
                    "com.github.I-hope1.Remold:plugin-" + targetModule + ":v" + normalizeVersion(ver),
                    "com.github.I-hope1.Remold:plugin-" + targetModule + ":" + ver);
            for (String coordinate : pluginCoordinates) {
                File resolved = resolveViaDetachedConfiguration(project, coordinate);
                if (resolved != null && resolved.exists()) return resolved;
            }

            File cacheDir = new File(project.getGradle().getGradleUserHomeDir(), "caches/remold");
            File cachedJar = new File(cacheDir, "remold-plugin-" + targetModule + "-" + ver + ".jar");
            if (isCompleteJar(cachedJar)) {
                return cachedJar;
            }

            project.getLogger().lifecycle("[Remold] Downloading plugin: remold-plugin-" + targetModule + ".jar (version: " + ver + ")...");
            List<String> pluginUrls = pluginDownloadUrls(targetModule, ver);
            cacheDir.mkdirs();
            for (String url : pluginUrls) {
                if (downloadRemoteJar(url, cachedJar)) {
                    project.getLogger().lifecycle("[Remold] Plugin ready: " + cachedJar.getAbsolutePath());
                    return cachedJar;
                }
            }
        }
        return null;
    }

    private static File resolveViaDetachedConfiguration(Project project, String notation) {
        try {
            Dependency dep = project.getDependencies().create(notation);
            Configuration detached = project.getConfigurations().detachedConfiguration(dep);
            detached.setTransitive(false);
            Set<File> files = detached.resolve();
            if (!files.isEmpty()) {
                return files.iterator().next();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static File syncIntoLocalRemold(File src, File dest) {
        if (src == null || !src.exists()) return dest;
        try {
            if (src.getCanonicalPath().equals(dest.getCanonicalPath())) {
                return src;
            } else if (src.lastModified() != 0L && dest.length() == src.length()
                    && dest.lastModified() == src.lastModified() && Files.mismatch(src.toPath(), dest.toPath()) == -1L) {
                return dest;
            } else {
                if (dest.getParentFile() != null) dest.getParentFile().mkdirs();
                Files.copy(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                dest.setLastModified(src.lastModified());
                return dest;
            }
        } catch (Exception ignored) {
            return src;
        }
    }

    public static boolean downloadRemoteJar(String urlStr, File targetFile) {
        String curUrl = urlStr;
        for (int hop = 0; hop < 5; hop++) {
            try {
                URI uri = URI.create(curUrl);
                HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(30000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "Remold-Gradle-Plugin");
                int code = conn.getResponseCode();
                if (code >= 300 && code <= 399) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) break;
                    curUrl = loc.startsWith("http") ? loc : uri.resolve(loc).toString();
                    continue;
                }
                if (code == 200) {
                    return saveJar(conn, targetFile.toPath());
                }
                break;
            } catch (Exception ignored) {
                break;
            }
        }
        return false;
    }

    /**
     * 响应体先写入同目录临时文件，长度与 zip 结构都通过后才移到 {@code target}。
     * 连接提前关闭时 {@link HttpURLConnection} 可能静默返回 EOF，因此必须显式比对长度。
     */
    private static boolean saveJar(HttpURLConnection conn, Path target) throws IOException {
        Path partial = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".part");
        try {
            long expected = conn.getContentLengthLong();
            long received;
            try (InputStream in = conn.getInputStream()) {
                received = Files.copy(in, partial);
            }
            if ((expected >= 0 && received != expected) || !isCompleteJar(partial.toFile())) {
                return false;
            }
            try {
                Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicMoveFailed) {
                Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } finally {
            Files.deleteIfExists(partial);
        }
    }

    /** 大于 1 KiB 且能读出 zip 中央目录；被截断的 jar 缺少尾部记录，打开即失败。 */
    static boolean isCompleteJar(File jar) {
        if (!jar.isFile() || jar.length() <= 1024) return false;
        try (ZipFile zip = new ZipFile(jar)) {
            return zip.size() > 0;
        } catch (IOException e) {
            return false;
        }
    }

    public static boolean usesMixinEcosystem(Project project) {
        if (project.getPlugins().hasPlugin("fabric-loom") || project.getExtensions().findByName("loom") != null) {
            return true;
        }
        try {
            for (Configuration cfg : project.getConfigurations()) {
                try {
                    for (Dependency dep : cfg.getDependencies()) {
                        if ("org.spongepowered".equals(dep.getGroup()) || "net.fabricmc".equals(dep.getGroup())) {
                            return true;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 是否属于 Minecraft Fabric / Quilt 生态：声明了 Loom 系插件、loom 扩展或 net.fabricmc / org.quiltmc 依赖。
     *
     * 命中即默认挂载 plugin-fabric（可用 {@code -Premold.autoFabric=false} 关闭）：class path group 注入、
     * {@code mods} 目录排除与残留制品巡检都在该插件里，缺失的表现是"热更静默不生效"。
     */
    public static boolean usesFabricEcosystem(Project project) {
        if (project.getPlugins().hasPlugin("fabric-loom")
                || project.getPlugins().hasPlugin("dev.architectury.loom")
                || project.getPlugins().hasPlugin("org.quiltmc.loom")
                || project.getExtensions().findByName("loom") != null) {
            return true;
        }
        try {
            for (Configuration cfg : project.getConfigurations()) {
                try {
                    for (Dependency dep : cfg.getDependencies()) {
                        String grp = dep.getGroup();
                        if ("net.fabricmc".equals(grp) || "org.quiltmc".equals(grp)) {
                            return true;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static boolean usesForgeEcosystem(Project project) {
        if (project.getPlugins().hasPlugin("net.minecraftforge.gradle")
                || project.getPlugins().hasPlugin("net.neoforged.moddev")
                || project.getPlugins().hasPlugin("net.neoforged.gradle.userdev")
                || project.getExtensions().findByName("neoForge") != null
                || project.getExtensions().findByName("minecraft") != null) {
            return true;
        }
        try {
            for (Configuration cfg : project.getConfigurations()) {
                try {
                    for (Dependency dep : cfg.getDependencies()) {
                        String grp = dep.getGroup();
                        if (grp != null && (grp.equals("net.minecraftforge") || grp.equals("net.neoforged") || grp.startsWith("net.neoforged"))) {
                            return true;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean containsIgnoreCase(List<String> list, String target) {
        for (String s : list) {
            if (s.equalsIgnoreCase(target)) return true;
        }
        return false;
    }

    /**
     * Reads the Remold release version embedded in an agent jar's manifest.
     *
     * <p>Prefers the dedicated {@code Remold-Version} attribute (written by this repository's
     * {@code shadowJar} manifest), falls back to the standard {@code Implementation-Version}.
     * Returns {@code null} when the jar is unreadable or carries neither attribute — callers must
     * treat that as "unknown", never as "matches".</p>
     */
    public static String readAgentVersion(File agentJar) {
        if (agentJar == null || !agentJar.isFile()) return null;
        try (JarFile jar = new JarFile(agentJar)) {
            if (jar.getManifest() == null || jar.getManifest().getMainAttributes() == null) return null;
            String version = jar.getManifest().getMainAttributes().getValue("Remold-Version");
            if (version == null || version.trim().isEmpty()) {
                version = jar.getManifest().getMainAttributes().getValue("Implementation-Version");
            }
            if (version == null) return null;
            version = version.trim();
            return version.isEmpty() ? null : version;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * How strictly the agent jar's structure is checked: {@code fail} (default), {@code warn}, or
     * {@code off}.
     *
     * <p>The escape hatch exists for builds that intentionally pin an older agent release. Making it
     * explicit means the default stays fail-closed (no silent fallback) while a deliberate pin is
     * still possible — and visible in the build log.</p>
     */
    static String agentJarCheckMode(Project project) {
        Object raw = project == null ? null : project.findProperty("remold.agentJarCheck");
        if (raw == null) return "fail";
        String text = raw.toString().trim().toLowerCase(Locale.ROOT);
        if (text.isEmpty()) return "fail";
        if ("warn".equals(text)) return "warn";
        if ("off".equals(text) || "false".equals(text)) return "off";
        return "fail";
    }

    /** Equality of version labels, tolerant of the {@code v} prefix used by JitPack tags. */
    static boolean sameVersion(String a, String b) {
        String na = normalizeVersion(a);
        String nb = normalizeVersion(b);
        return !na.isEmpty() && na.equals(nb);
    }

    /**
     * Whether an auto-discovered local agent jar must be replaced by the configured release.
     *
     * <p>Only a <b>known mismatch</b> triggers a refresh: if either side is unknown (no configured
     * version, or a pre-versioning jar without manifest metadata) there is nothing to prove, so the
     * local jar is kept and the caller only emits a notice.</p>
     */
    static boolean shouldRefreshAgent(boolean versionConfigured, String configuredVersion, String agentVersion) {
        if (!versionConfigured || configuredVersion == null || agentVersion == null) return false;
        return !sameVersion(configuredVersion, agentVersion);
    }

    private static String normalizeVersion(String version) {
        if (version == null) return "";
        String v = version.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        return v;
    }

    static List<String> agentDownloadUrls(String ver) {
        String bare = normalizeVersion(ver);
        Set<String> urls = new LinkedHashSet<>();
        if (!bare.isEmpty()) {
            urls.add("https://github.com/I-hope1/Remold/releases/download/v" + bare + "/remold-agent.jar");
            urls.add("https://github.com/I-hope1/Remold/releases/download/" + bare + "/remold-agent.jar");
        }
        if (ver != null && !ver.trim().isEmpty()) {
            urls.add("https://github.com/I-hope1/Remold/releases/download/" + ver.trim() + "/remold-agent.jar");
        }
        return new ArrayList<>(urls);
    }

    static List<String> pluginDownloadUrls(String targetModule, String ver) {
        String bare = normalizeVersion(ver);
        Set<String> urls = new LinkedHashSet<>();
        if (!bare.isEmpty()) {
            urls.add("https://github.com/I-hope1/Remold/releases/download/v" + bare + "/remold-plugin-" + targetModule + "-" + bare + ".jar");
            urls.add("https://github.com/I-hope1/Remold/releases/download/v" + bare + "/remold-plugin-" + targetModule + ".jar");
            urls.add("https://github.com/I-hope1/Remold/releases/download/" + bare + "/remold-plugin-" + targetModule + "-" + bare + ".jar");
            urls.add("https://github.com/I-hope1/Remold/releases/download/" + bare + "/remold-plugin-" + targetModule + ".jar");
        }
        if (ver != null && !ver.trim().isEmpty()) {
            String trimmed = ver.trim();
            urls.add("https://github.com/I-hope1/Remold/releases/download/" + trimmed + "/remold-plugin-" + targetModule + "-" + trimmed + ".jar");
            urls.add("https://github.com/I-hope1/Remold/releases/download/" + trimmed + "/remold-plugin-" + targetModule + ".jar");
        }
        return new ArrayList<>(urls);
    }

    /**
     * Whether the build-completion marker is enabled for this project.
     *
     * <p>Precedence: DSL {@code buildTrigger} (non-null wins) &gt; project property
     * {@code remold.buildTrigger} &gt; default {@code true}. A disabled marker means the plugin neither
     * writes the file nor passes {@code -Dremold.agent.build_trigger_file}; the agent then behaves exactly
     * like before (pure {@code fileShakeMs} fallback).</p>
     */
    static boolean isBuildTriggerEnabled(Project project, RemoldExtension ext) {
        if (ext != null && ext.getBuildTrigger() != null) {
            return ext.getBuildTrigger();
        }
        Object raw = project == null ? null : project.findProperty("remold.buildTrigger");
        if (raw == null) return true;
        String text = raw.toString().trim();
        if (text.isEmpty()) return true;
        return !("false".equalsIgnoreCase(text) || "off".equalsIgnoreCase(text));
    }

    /** The marker file the agent is told to watch; lives next to {@code remold.args} under the build dir. */
    static File buildTriggerMarkerFile(Project project) {
        File buildDir = project.getLayout().getBuildDirectory().getAsFile().get();
        return BuildTriggerWriter.markerFile(buildDir);
    }

    private static void addAgentProperties(Project project, RemoldExtension ext, List<String> jvmArgs) {
        addIntegerOption(project, jvmArgs, "remold.agent.file_shake_ms", ext.getFileShakeMs(),
                "remold.fileShakeMs", "remold.agent.file_shake_ms");
        addIntegerOption(project, jvmArgs, "remold.agent.asset_shake_ms", ext.getAssetShakeMs(),
                "remold.assetShakeMs", "remold.agent.asset_shake_ms");
        addBooleanOption(project, jvmArgs, "remold.agent.two_phase", ext.getTwoPhase(),
                "remold.twoPhase", "remold.agent.two_phase");
        addCsvOption(project, jvmArgs, "remold.agent.init_drift.parents", ext.getInitDriftParents(),
                "remold.initDriftParents", "remold.agent.init_drift.parents");
        addCsvOption(project, jvmArgs, "remold.agent.init_drift.apply_holders", ext.getInitDriftApplyHolders(),
                "remold.initDriftApplyHolders", "remold.agent.init_drift.apply_holders");
        addIntegerOption(project, jvmArgs, "remold.agent.ready_timeout_ms", ext.getReadyTimeoutMs(),
                "remold.readyTimeoutMs", "remold.agent.ready_timeout_ms");
        addIntegerOption(project, jvmArgs, "remold.agent.batch_stall_ms", ext.getBatchStallMs(),
                "remold.batchStallMs", "remold.agent.batch_stall_ms");
        addBooleanOption(project, jvmArgs, "remold.agent.perf_log", ext.getPerfLog(),
                "remold.perfLog", "remold.agent.perf_log");
        addBooleanOption(project, jvmArgs, "remold.agent.diff_log", ext.getDiffLog(),
                "remold.diffLog", "remold.agent.diff_log");
        addStringOption(project, jvmArgs, "remold.path.libtool", ext.getLibtoolPath(),
                "remold.libtoolPath", "remold.path.libtool");
    }

    private static void addIntegerOption(
            Project project,
            List<String> jvmArgs,
            String sysProp,
            Integer dslValue,
            String... propKeys) {
        if (dslValue != null) {
            jvmArgs.add("-D" + sysProp + "=" + dslValue);
            return;
        }
        Object raw = findPropertyValue(project, propKeys);
        if (raw == null) return;
        if (raw instanceof Number) {
            jvmArgs.add("-D" + sysProp + "=" + ((Number) raw).intValue());
            return;
        }
        String text = raw.toString().trim();
        if (text.isEmpty()) return;
        try {
            jvmArgs.add("-D" + sysProp + "=" + Integer.parseInt(text));
        } catch (NumberFormatException e) {
            throw new GradleException("[Remold] Invalid integer for " + sysProp + ": " + text, e);
        }
    }

    private static void addBooleanOption(
            Project project,
            List<String> jvmArgs,
            String sysProp,
            Boolean dslValue,
            String... propKeys) {
        if (dslValue != null) {
            jvmArgs.add("-D" + sysProp + "=" + dslValue);
            return;
        }
        Object raw = findPropertyValue(project, propKeys);
        if (raw == null) return;
        if (raw instanceof Boolean) {
            jvmArgs.add("-D" + sysProp + "=" + raw);
            return;
        }
        String text = raw.toString().trim();
        if (text.isEmpty()) return;
        if ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text)) {
            jvmArgs.add("-D" + sysProp + "=" + Boolean.parseBoolean(text));
            return;
        }
        throw new GradleException("[Remold] Invalid boolean for " + sysProp + ": " + text);
    }

    private static void addStringOption(
            Project project,
            List<String> jvmArgs,
            String sysProp,
            String dslValue,
            String... propKeys) {
        String resolved = dslValue;
        if (resolved == null) {
            Object raw = findPropertyValue(project, propKeys);
            resolved = raw != null ? raw.toString() : null;
        }
        if (resolved == null) return;
        String trimmed = resolved.trim();
        if (!trimmed.isEmpty()) {
            jvmArgs.add("-D" + sysProp + "=" + trimmed);
        }
    }

    private static void addCsvOption(
            Project project,
            List<String> jvmArgs,
            String sysProp,
            List<String> dslValues,
            String... propKeys) {
        List<String> items = new ArrayList<>();
        if (dslValues != null && !dslValues.isEmpty()) {
            for (String value : dslValues) {
                addTrimmedCsvParts(items, value);
            }
        } else {
            Object raw = findPropertyValue(project, propKeys);
            if (raw != null) {
                addTrimmedCsvParts(items, raw.toString());
            }
        }
        if (!items.isEmpty()) {
            jvmArgs.add("-D" + sysProp + "=" + String.join(",", items));
        }
    }

    private static void addTrimmedCsvParts(List<String> target, String raw) {
        if (raw == null) return;
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                target.add(trimmed);
            }
        }
    }

    private static Object findPropertyValue(Project project, String... propKeys) {
        if (project == null || propKeys == null) return null;
        for (String key : propKeys) {
            Object val = project.findProperty(key);
            if (val != null) return val;
        }
        return null;
    }
}
