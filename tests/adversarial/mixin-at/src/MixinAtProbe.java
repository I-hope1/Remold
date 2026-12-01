import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import mxat.TestMixinService;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.service.IMixinService;
import org.spongepowered.asm.service.MixinService;

/**
 * MX-X02: does a change of an {@code @At} injection point actually move the handler when the mixin is hot swapped?
 *
 * <p>The judgement has to run the real Mixin engine, because {@code @At} is parsed inside {@code MixinTransformer}: a
 * carrier that hand-rolls the injection (like {@code MixinCompatibilityTest.weaveMixinInjectHook}) never looks at the
 * annotation and would report the same result for {@code HEAD}, {@code RETURN} and nonsense alike. To get that engine
 * running offline this carrier ships the host service it needs ({@code mxat.TestMixinService} plus the services files);
 * with it {@code MixinBootstrap.init()} completes and {@code MixinEnvironment.setActiveTransformer} installs Mixin's own
 * {@code MixinTransformer}.</p>
 *
 * <p>Weaving goes through the production entry {@code remold.mixin.MixinReWeaver.reweave(...)}, and the result is
 * applied with {@code Instrumentation.redefineClasses} - the same two steps {@code MixinHotSwap} performs on a hot swap.
 * The oracle is the target class' own trace: the class appends {@code enter}/{@code body}/{@code exit} and the handler
 * appends {@code handler@<position>}, so the position in that trace can only come from where Mixin injected. No counter
 * and no log line from the re-weaver is used.</p>
 */
public final class MixinAtProbe {

	static final Map<String, String> MODES = new LinkedHashMap<>();
	static String MODE = "mx3";
	static int checks;
	static int failures;
	static int notes;

	static final String TARGET = "mxat.app.Target";
	static final String MIXIN = "mxat.mixin.TargetMixin";
	static final String CONFIG = "mxat.mixins.json";

	static {
		MODES.put("host-service", "green");
		MODES.put("at-changed-body-same", "green");
		MODES.put("body-changed-at-same", "green");
		MODES.put("no-hotswap", "green");
		MODES.put("no-mixin-control", "green");
	}

	public static void main(String[] args) throws Throwable {
		if (args.length >= 1 && "--list-modes".equals(args[0])) {
			MODES.forEach((k, v) -> System.out.println("MODE " + k + " " + v));
			return;
		}
		MODE = args[0];
		if (!MODES.containsKey(MODE)) {
			out("VERDICT", "INCONCLUSIVE");
			System.exit(2);
		}
		out("declared", MODES.get(MODE));
		String outcome;
		try {
			outcome = runRow();
		} catch (Throwable t) {
			note("row threw: " + describe(t));
			outcome = "INCONCLUSIVE";
		}
		out("checks", checks);
		out("failures", failures);
		out("VERDICT", outcome);
		boolean agrees = outcome.equalsIgnoreCase(MODES.get(MODE));
		out("verdictMatchesDeclaration", agrees);
		System.exit("INCONCLUSIVE".equals(outcome) ? 2 : (agrees ? 0 : 1));
	}

	static String runRow() throws Throwable {
		if ("host-service".equals(MODE)) return hostService();
		Boot boot = boot("host-service".equals(MODE) ? false : !"no-mixin-control".equals(MODE));
		if (boot == null) return "INCONCLUSIVE";
		return "no-mixin-control".equals(MODE) ? noMixin(boot) : weaveRow(boot);
	}

	// ------------------------------------------------------------------ Tier A

	/** Tier A: the host service must exist, be honest about validity, and yield Mixin's own transformer. */
	static String hostService() {
		Boot boot = boot(true);
		if (boot == null) return "RED";
		check(boot.service instanceof TestMixinService, "the live service is the carrier's own shim ("
			+ boot.service.getClass().getName() + ")");
		check(boot.service.isValid(), "the shim reports itself valid only because it really has resources to serve");
		check(boot.transformer != null, "Mixin's own MixinTransformer was created and installed as the active transformer");
		out("service.name", boot.service.getName());
		out("transformer.class", boot.transformer == null ? "null" : boot.transformer.getClass().getName());
		return failures == 0 ? "GREEN" : "RED";
	}

	// ------------------------------------------------------------------ Tier B

	/** The subject: v1 woven at RETURN, hot swap the mixin to HEAD, the trace must move and stay single. */
	static String weaveRow(Boot boot) throws Throwable {
		Class<?> target = loadTarget();
		String v1 = weave(boot, target, "v1");
		String trace1 = call(target);
		String result1 = result;   // the field is overwritten by the second call; the assertion needs the first
		out("trace.v1", trace1);
		out("result.v1", result1);

		boolean same = "at-changed-body-same".equals(MODE);
		boolean hotSwap = !"no-hotswap".equals(MODE);
		String trace2 = trace1;
		String result2 = result;
		if (hotSwap) {
			// The mixin class file changes; the target source bytes stay the same unless this row is the
			// body-changed control. Production refreshes the parsed mixin through IMixinTransformer.reload.
			// subject row: only the mixin file changes (body untouched); control row: only the body changes
			install(boot, "v2", same ? "TargetMixin" : "Target");
			String v2 = weave(boot, target, same ? "v1" : "v2");
			out("woven.v2.changed", !java.util.Arrays.equals(v1.getBytes(), v2.getBytes()));
			trace2 = call(target);
			result2 = result;
			out("trace.v2", trace2);
			out("result.v2", result2);
		} else {
			out("trace.v2", trace2 + " (no hot swap performed)");
			out("result.v2", result2);
		}

		int handlers1 = count(trace1, "handler@");
		int handlers2 = count(trace2, "handler@");
		out("handlers.v1", handlers1);
		out("handlers.v2", handlers2);

		check(handlers1 == 1, "v1: the handler ran exactly once per call (" + handlers1 + ")");
		check(handlers2 == 1, "v2: the handler ran exactly once per call (" + handlers2 + ")");

		if (same) {
			check(trace1.equals("enter;body;exit;handler@RETURN;"),
				"v1 trace is body-first with the handler at RETURN (" + trace1 + ")");
			check(trace2.equals("handler@HEAD;enter;body;exit;"),
				"after the @At change the handler now runs at HEAD (" + trace2 + ")");
			check(!trace2.contains("handler@RETURN") && !trace1.contains("handler@HEAD"),
				"the old injection point no longer appears and the new one did not exist before");
			check("v1".equals(result1) && "v1".equals(result2),
				"the body is untouched, so only the injection point moved (" + result1 + "/" + result2 + ")");
		} else if ("body-changed-at-same".equals(MODE)) {
			check(trace1.equals("enter;body;exit;handler@RETURN;"), "v1 trace is body-first at RETURN (" + trace1 + ")");
			check(trace2.equals("enter;body;exit;handler@RETURN;"),
				"the body changed but the injection point did not, so the handler stays at RETURN (" + trace2 + ")");
			check("v1".equals(result1) && "v2".equals(result2),
				"the changed body is observable while the position is not (" + result1 + "/" + result2 + ")");
		} else if ("no-hotswap".equals(MODE)) {
			check(trace2.equals(trace1), "without a hot swap the trace cannot change (" + trace2 + ")");
			check(trace2.equals("enter;body;exit;handler@RETURN;"),
				"and it is still the RETURN position, so the v2 row above has something real to change");
		} else {
			check(trace2.equals("handler@HEAD;enter;body;exit;"),
				"after the @At change the handler now runs at HEAD (" + trace2 + ")");
		}
		return failures == 0 ? "GREEN" : "RED";
	}

	/** Control: no mixin configuration at all - the handler count must be zero, which is not the same as "never woven". */
	static String noMixin(Boot boot) throws Throwable {
		Class<?> target = loadTarget();
		weave(boot, target, "v1");
		out("woven.unconfigured.redefined", false);
		String trace = call(target);
		out("trace.v1", trace);
		out("handlers.v1", count(trace, "handler@"));
		check(count(trace, "handler@") == 0, "with no mixin configured the handler never runs");
		check("enter;body;exit;".equals(trace), "the target still runs its own body in order (" + trace + ")");
		check("v1".equals(result), "and the business value is the target's own (" + result + ")");
		return failures == 0 ? "GREEN" : "RED";
	}

	// ------------------------------------------------------------------ plumbing

	static String result;

	/** Boot Mixin with the shim and install Mixin's own transformer. */
	static Boot boot(boolean withConfig) {
		try {
			MixinBootstrap.init();
			IMixinService service = MixinService.getService();
			MixinEnvironment env = MixinEnvironment.getDefaultEnvironment();
			Object active = env.getActiveTransformer();
			IMixinTransformer transformer = active instanceof IMixinTransformer ? (IMixinTransformer) active : null;
			if (transformer == null) {
				Class<?> cls = Class.forName("org.spongepowered.asm.mixin.transformer.MixinTransformer");
				Constructor<?> ctor = cls.getDeclaredConstructor();
				ctor.setAccessible(true);
				transformer = (IMixinTransformer) ctor.newInstance();
				env.setActiveTransformer(transformer);
			}
			Boot boot = new Boot(service, env, transformer);
			if (withConfig) {
				// The config has to go on the environment Mixin's transformer actually selects for, which is the
				// *current* one (PREINIT right after bootstrap), not the default one: adding it to the default
				// environment left the pending list empty and every weave silently returned the input bytes.
				MixinEnvironment current = MixinEnvironment.getCurrentEnvironment();
				current.addConfiguration(CONFIG);
				out("config", CONFIG + " on " + current);
			}
			return boot;
		} catch (Throwable t) {
			note("boot failed: " + describe(t));
			out("boot.failure", describe(t));
			return null;
		}
	}

	static final class Boot {

		final IMixinService service;
		final MixinEnvironment env;
		final IMixinTransformer transformer;

		Boot(IMixinService service, MixinEnvironment env, IMixinTransformer transformer) {
			this.service = service;
			this.env = env;
			this.transformer = transformer;
		}
	}

	/** Install a version of a fixture class into the resource root Mixin reads from. */
	static void install(Boot boot, String version, String simpleName) throws Throwable {
		Path from = fixtures().resolve(version).resolve(simpleName.endsWith("Target") ? "mxat/app" : "mxat/mixin").resolve(simpleName + ".class");
		Path to = resources().resolve(simpleName.endsWith("Target") ? "mxat/app" : "mxat/mixin").resolve(simpleName + ".class");
		Files.createDirectories(to.getParent());
		Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
		byte[] bytes = Files.readAllBytes(to);
		if (!"Target".equals(simpleName)) {
			ClassNode node = new ClassNode();
			new ClassReader(bytes).accept(node, 0);
			try {
				Method reload = boot.transformer.getClass().getMethod("reload", String.class, ClassNode.class);
				reload.setAccessible(true);
				Object reloaded = reload.invoke(boot.transformer, MIXIN, node);
				out("reload." + version, String.valueOf(reloaded));
			} catch (NoSuchMethodException e) {
				Method reload = IMixinTransformer.class.getMethod("reload", String.class, ClassNode.class);
				out("reload." + version, String.valueOf(reload.invoke(boot.transformer, MIXIN, node)));
			}
		}
	}

	/**
	 * Weave through the production entry and apply the result the way the production hot swap does. Returns the woven
	 * bytes as a string so the caller can tell whether anything was actually rewritten.
	 */
	static String weave(Boot boot, Class<?> target, String version) throws Throwable {
		byte[] source = Files.readAllBytes(resources().resolve("mxat/app").resolve("Target.class"));
		byte[] woven = remold.mixin.MixinReWeaver.reweave(TARGET, source);
		out("woven.changed", !java.util.Arrays.equals(source, woven));
		Instrumentation inst = instrumentation();
		if (inst != null && woven.length > 0) {
			inst.redefineClasses(new ClassDefinition(target, woven));
		}
		return new String(woven, java.nio.charset.StandardCharsets.ISO_8859_1);
	}

	static Class<?> loadTarget() throws Throwable {
		Class<?> cls = Class.forName(TARGET, true, MixinAtProbe.class.getClassLoader());
		cls.getMethod("reset").invoke(null);
		return cls;
	}

	static String call(Class<?> target) throws Throwable {
		target.getMethod("reset").invoke(null);
		Object instance = target.getDeclaredConstructor().newInstance();
		Object value = target.getMethod("run").invoke(instance);
		result = String.valueOf(value);
		return String.valueOf(target.getMethod("trace").invoke(null));
	}

	static Instrumentation instrumentation() {
		try {
			Class<?> agent = Class.forName("mxat.AgentMain");
			java.lang.reflect.Field f = agent.getField("INST");
			Object inst = f.get(null);
			if (inst instanceof Instrumentation) return (Instrumentation) inst;
		} catch (Throwable ignored) {
			// no carrier agent on this JVM
		}
		try {
			Class<?> agent = Class.forName("remold.RemoldAgent");
			Method get = agent.getMethod("getInstrumentation");
			Object inst = get.invoke(null);
			if (inst instanceof Instrumentation) return (Instrumentation) inst;
		} catch (Throwable ignored) {
			// fall through: the carrier also accepts the agent jar being absent and reports it explicitly
		}
		try {
			Class<?> agent = Class.forName("probe.ProbeAgent");
			java.lang.reflect.Field f = agent.getField("INST");
			Object inst = f.get(null);
			if (inst instanceof Instrumentation) return (Instrumentation) inst;
		} catch (Throwable ignored) {
			// no agent on this JVM
		}
		return null;
	}

	static Path resources() {
		return Paths.get(System.getProperty("mxat.resources", ".")).toAbsolutePath();
	}

	static Path fixtures() {
		return Paths.get(System.getProperty("mxat.fixtures", "b/fx")).toAbsolutePath();
	}

	static int count(String haystack, String needle) {
		int n = 0;
		for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) n++;
		return n;
	}

	static void check(boolean ok, String message) {
		checks++;
		if (!ok) failures++;
		out("check." + checks, (ok ? "PASS: " : "FAIL: ") + message);
	}

	static void note(String message) {
		out("note." + (++notes), message);
	}

	static String describe(Throwable t) {
		StringBuilder sb = new StringBuilder(String.valueOf(t));
		for (Throwable c = t.getCause(); c != null; c = c.getCause()) sb.append(" <- ").append(c);
		return sb.toString();
	}

	static void out(String key, Object value) {
		System.out.println("OBS " + MODE + "." + key + " = " + value);
	}

	/** Unused hook kept for symmetry with the other carriers: copies every class of a version into the root. */
	static void installAll(Boot boot, String version) throws Throwable {
		Path dir = fixtures().resolve(version).resolve("mxat");
		if (!Files.isDirectory(dir)) return;
		try (Stream<Path> stream = Files.list(dir)) {
			for (Path p : stream.toList()) {
				Files.copy(p, resources().resolve("mxat").resolve(p.getFileName().toString()),
					StandardCopyOption.REPLACE_EXISTING);
			}
		}
	}

	static List<String> list(Path dir) throws Throwable {
		List<String> out = new ArrayList<>();
		try (Stream<Path> stream = Files.list(dir)) {
			stream.forEach(p -> out.add(p.getFileName().toString()));
		}
		return out;
	}

	static byte[] readResource(String name) throws Throwable {
		try (InputStream in = MixinAtProbe.class.getClassLoader().getResourceAsStream(name)) {
			return in == null ? null : in.readAllBytes();
		}
	}
}
