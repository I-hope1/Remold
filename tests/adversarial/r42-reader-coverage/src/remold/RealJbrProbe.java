package remold;

import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Drives the reader scan under a <b>real</b> agent: this JVM is started with {@code -javaagent:remold-agent.jar}, so
 * {@link RemoldAgent#getInstrumentation()} is the Instrumentation the JVM handed to {@code premain} -
 * {@code getAllLoadedClasses()} really enumerates, {@code isModifiableClass} really answers. The sibling
 * {@code CoverageProbe} runs the same scan with a stub, which is fine for the mapping variations but cannot say
 * anything about the real reader universe; nothing here reuses that stub.
 *
 * <p>One scenario per process: the scan reads the <i>loaded</i> classes, so a second scenario in the same JVM would
 * inherit the first one's universe. The shell passes one scenario name and one work directory.</p>
 */
public final class RealJbrProbe {

	/** A stub Instrumentation would report far fewer than this; a real JVM on any JDK has thousands. */
	static final int REAL_CLASS_FLOOR = 500;

	public static void main(String[] args) throws Throwable {
		String mode = args[0];
		Path work = Paths.get(args[1]).toAbsolutePath();
		Path root = work.resolve("root");
		Path fixtures = work.resolve("fixtures");

		Instrumentation inst = RemoldAgent.getInstrumentation();
		int loaded = inst == null ? -1 : inst.getAllLoadedClasses().length;
		out("instrumentation.present", inst != null);
		out("instrumentation.loadedClasses", loaded);
		out("instrumentation.kind", inst == null ? "absent" : loaded >= REAL_CLASS_FLOOR ? "real" : "stub-or-empty");
		if (inst == null || loaded < REAL_CLASS_FLOOR) {
			// Without a real Instrumentation every reading below would describe a stub, not a JVM.
			out("verdict", "INCONCLUSIVE");
			out("reason", "no real Instrumentation: the agent did not install one in this JVM");
			System.exit(2);
			return;
		}

		// The scenario's root contains the old Victim and exactly one Reader variant; loading them from there puts their
		// CodeSource under the root, which is what makes them project classes for the scan.
		Path victimOld = fixtures.resolve("v1/r42real/Victim.class");
		Path victimNew = switch (mode) {
			case "no-removal" -> fixtures.resolve("v2b/r42real/Victim.class");
			default -> fixtures.resolve("v2/r42real/Victim.class");
		};
		byte[] newBytes = Files.readAllBytes(victimNew);
		Map<String, byte[]> batch = new LinkedHashMap<>();
		batch.put("r42real.Victim", newBytes);

		Map<String, Path> classToPath = new LinkedHashMap<>();
		switch (mode) {
			case "not-scanned-empty-roots" -> { }
			case "not-scanned-unmapped" -> classToPath.put("r42real.Other",
					root.resolve("r42real/Other.class"));
			default -> classToPath.put("r42real.Victim", root.resolve("r42real/Victim.class"));
		}

		out("batch.classes", batch.keySet());
		out("classToPath", classToPath);
		out("root.classFiles", classFiles(root));

		// Load the fixture classes from the scenario root so the real Instrumentation enumerates them.
		URL[] urls = { root.toUri().toURL() };
		try (URLClassLoader loader = new URLClassLoader(urls, RealJbrProbe.class.getClassLoader())) {
			Class<?> victim = Class.forName("r42real.Victim", true, loader);
			out("loaded.victim.codeSource", String.valueOf(victim.getProtectionDomain().getCodeSource()));
			// Which reader is in THIS scenario's root is the scenario's own input: load exactly those, so a class
			// that was never placed there cannot contribute readers from a stale directory listing.
			for (String reader : List.of("ReaderA", "ReaderB")) {
				if (Files.exists(root.resolve("r42real/" + reader + ".class"))) {
					out("loaded.reader", Class.forName("r42real." + reader, true, loader).getName());
				}
			}
			out("loaded.victim.path", victimOld.getFileName().toString());
		}

		Map<String, RemoldAgent.RemovedMemberScan> scans;
		if ("decision-unscanned".equals(mode)) {
			// The third independence reason (a batch class missing from the reader universe / its runtime bytecode
			// uncached) cannot be produced from this carrier's inputs - it needs a torn batch. What the carrier CAN do
			// is hand the decision layer the same placeholder the product builds on abort, and check it refuses
			// instead of reading "not scanned" as "no readers".
			scans = Map.of("r42real.Victim", RemoldAgent.RemovedMemberScan.unscanned(false, false, List.of()));
			out("scan.source", "synthetic placeholder: RemovedMemberScan.unscanned (product's own abort shape)");
		} else {
			try {
				scans = RemovedMemberScanner.scan(batch, classToPath);
				out("scan.source", "RemovedMemberScanner.scan");
			} catch (Throwable t) {
				out("scan.threw", t.getClass().getName() + ": " + t.getMessage());
				out("scan.source", "scan threw; no decision reached");
				out("verdict", "REJECT(exception)");
				out("reasonSource", "RemovedMemberScanner: caught by the product's abort path, never folded into no-readers");
				System.exit(0);
				return;
			}
		}

		// The verdict is derived from the two class files, not from a field list this harness supplies: the input to
		// the gate is the bytecode pair plus what the scan found, exactly as the hot-update path feeds it.
		byte[] oldBytes = Files.readAllBytes(victimOld);
		RemoldAgent.RemovedMemberScan scan = scans.getOrDefault("r42real.Victim",
				RemoldAgent.RemovedMemberScan.NOT_SCANNED);
		Set<String> batchNames = new LinkedHashSet<>(batch.keySet());
		RemoldAgent.LayoutDecision decision = RemoldAgent.decideLayout("r42real.Victim", oldBytes, newBytes,
				LayoutGate.MODE_REJECT, RemoldAgent.Liveness.NONE, batchNames, scan);

		out("layout.verdict", decision.layout() == null ? "none" : decision.layout().verdict());
		out("scan.scanned", scan.scanned());
		out("scan.readers", scan.readers());
		out("scan.dispatchShifted", scan.dispatchShifted());
		out("verdict", decision.action());
		out("reason", decision.reason() == null ? "(none: the action carries no free-text reason)" : decision.reason());
		out("dropped", decision.dropped());
		out("reasonSource", reasonSource(decision, scan));
		System.exit(0);
	}

	/** Which branch produced the verdict: the reading has to name where the refusal came from. */
	static String reasonSource(RemoldAgent.LayoutDecision decision, RemoldAgent.RemovedMemberScan scan) {
		return switch (decision.action()) {
			case REJECT -> {
				String reason = decision.reason() == null ? "" : decision.reason();
				if (reason.contains("could not complete")) {
					yield "LayoutDecisionEngine REMOVED_FIELD && !scan.scanned() branch"
							+ " (reason names the incomplete scan, not the liveness check)";
				}
				if (reason.startsWith("field type changed")) {
					yield "LayoutDecisionEngine field-type-change branch";
				}
				yield "LayoutDecisionEngine REMOVED_FIELD && scan.hasFindings() branch";
			}
			case WAIVE_NO_READERS -> "LayoutDecisionEngine REMOVED_FIELD && scan.scanned() && !hasFindings() branch";
			case WAIVE -> "LayoutDecisionEngine no-removal branch (fall-through to the liveness check)";
			case PASS -> "LayoutDecisionEngine nothing-to-judge branch (no member removed, so the scan never ran"
					+ " and there is nothing to refuse)";
			case WAIVE_REINIT -> "LayoutDecisionEngine reinit branch";
			default -> decision.action().toString();
		};
	}

	static List<String> classFiles(Path root) {
		if (!Files.isDirectory(root)) return List.of();
		try (var stream = Files.walk(root)) {
			return stream.filter(Files::isRegularFile)
					.map(p -> root.relativize(p).toString())
					.sorted()
					.toList();
		} catch (Exception e) {
			return List.of("(unreadable: " + e.getClass().getSimpleName() + ")");
		}
	}

	static void out(String k, Object v) {
		System.out.println("OBS " + k + " = " + v);
	}
}
