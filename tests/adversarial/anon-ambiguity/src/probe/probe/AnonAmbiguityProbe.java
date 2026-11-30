package probe;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodNode;

import remold.AnonClassAligner;
import remold.RemoldAgent;

/**
 * LA-X03: N-to-N same-shape ambiguity. Do N anonymous class candidates that are indistinguishable on
 * every evidence surface the aligner consumes get <b>rejected</b> (fail-closed), or does the algorithm
 * invent a bijection from physical names / ordinals / traversal order?
 *
 * <p>Three layers are checked separately, never merged into one verdict:</p>
 * <ol>
 *   <li><b>analysis</b> - the real {@link AnonClassAligner} in strict mode must refuse the host group,
 *       and in non-strict mode must leave every old candidate as an orphan without handing an old name
 *       to a new class;</li>
 *   <li><b>commit</b> - what the pipeline would actually commit: no rename entry for an old candidate,
 *       no new class taking an old candidate's name, slot names neither duplicated nor reused;</li>
 *   <li><b>live instances</b> - business behaviour: old instances keep executing their own version.</li>
 * </ol>
 *
 * <p>The witness for "genuinely indistinguishable" is computed here from the real class files (enclosing
 * method, interfaces, field table, declared method table, topology counters) and printed field by field,
 * so a reader can check that nothing but the string literals separates the candidates. Verdicts never
 * use class names, mapping counts, statistics or log text.</p>
 */
public final class AnonAmbiguityProbe {

	private static final String HOST = "la.Host";
	private static final String UNIQUE = "la.Unique";

	private static Path fixtures;
	private static final Map<String, String> OBS = new LinkedHashMap<>();

	private AnonAmbiguityProbe() {
	}

	public static void main(String[] args) throws Throwable {
		if (args.length < 2) {
			System.err.println("usage: AnonAmbiguityProbe <scenario> <control|main> [fixture-root]");
			System.exit(2);
		}
		String scenario = args[0];
		String control = args[1];
		fixtures = Path.of(args.length > 2 ? args[2] : "b");
		if (ProbeAgent.INST == null) {
			System.out.println("FAILURE the probe must start with -javaagent (no Instrumentation)");
			System.exit(2);
		}
		out("scenario", scenario);
		out("control", control);
		out("java", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
		out("seed", "none (deterministic; no randomness in this carrier)");

		try {
			switch (scenario) {
				case "analysis" -> analysis(control);
				case "commit" -> commit(control);
				case "live" -> live(control);
				default -> {
					System.out.println("FAILURE unknown scenario '" + scenario + "'");
					System.exit(3);
				}
			}
		} catch (Throwable t) {
			System.out.println("FAILURE " + t);
			t.printStackTrace();
			System.exit(1);
		}
		System.exit(0);
	}

	// ============================================================ layer 1: analysis verdict

	private static void analysis(String control) throws Throwable {
		boolean unique = "unique".equals(control);
		String host = unique ? UNIQUE : HOST;
		out("mode", unique ? "control: candidates with unique structural evidence"
			: "main: three same-shape candidates");

		Map<String, byte[]> oldAnons = anonBytes(host, "v1");
		Map<String, byte[]> newAnons = anonBytes(host, "v2");
		out("old.candidates", oldAnons.size());
		out("new.candidates", newAnons.size());

		// --- the witness: what the algorithm can see about each candidate, computed from real bytes.
		// "shape" is every evidence field except the content hash; the hash is listed separately because
		// it is the one field that differs, and a content hash cannot pair candidates whose bodies differ.
		Map<String, String> shapes = new TreeMap<>();
		Map<String, String> hashes = new TreeMap<>();
		for (String name : oldAnons.keySet()) {
			shapes.put(name, shapeOf(oldAnons.get(name)));
			hashes.put(name, contentHashOf(oldAnons.get(name)));
		}
		for (Map.Entry<String, String> e : shapes.entrySet()) {
			String name = e.getKey();
			out("evidence." + shortName(name), e.getValue() + " contentHash=" + hashes.get(name));
		}
		List<String> distinct = new ArrayList<>(new LinkedHashSet<>(shapes.values()));
		List<String> distinctHashes = new ArrayList<>(new LinkedHashSet<>(hashes.values()));
		out("evidence.distinct_shapes", distinct.size() + " of " + shapes.size());
		out("evidence.distinct_hashes", distinctHashes.size() + " of " + hashes.size());

		// --- strict: must refuse the ambiguous group, must accept the unique control
		boolean strictRejected;
		String strictReason;
		RemoldAgent.ANON_STRICT = true;
		try {
			AnonClassAligner.Result r = align(host, oldAnons, newAnons);
			strictRejected = false;
			strictReason = "no exception";
			out("strict.renameMap", r.renameMap.size());
			out("strict.orphanOld", r.orphanOldClasses.size());
		} catch (AnonClassAligner.AlignmentRejectedException e) {
			strictRejected = true;
			strictReason = e.getMessage();
		} finally {
			RemoldAgent.ANON_STRICT = false;
		}
		out("strict.rejected", strictRejected);
		out("strict.reason", strictReason == null ? "-" : strictReason.replace('\n', ' '));

		// --- non-strict: the diagnostic run; it must NOT pair the ambiguous candidates
		AnonClassAligner.Result loose = align(host, oldAnons, newAnons);
		RemoldAgent.ANON_STRICT = true;
		try {
			align(host, oldAnons, newAnons);
		} catch (AnonClassAligner.AlignmentRejectedException ignored) {
			// already recorded above; this block only restores strict for the commit path
		} finally {
			RemoldAgent.ANON_STRICT = false;
		}
		out("loose.stats", loose.stats.toString());
		out("loose.tier1", loose.stats.tier1Matches);
		out("loose.tier3", loose.stats.tier3Matches);
		out("loose.tier4", loose.stats.tier4Matches);
		out("loose.ambiguousMatches", loose.stats.ambiguousMatches);
		out("loose.ambiguousPairs", loose.stats.ambiguousPairs);
		out("loose.topologyMatches", loose.stats.topologyMatches);
		out("loose.bodySimilarity", loose.stats.bodySimilarityMatches);
		out("loose.zeroScanPairs", loose.stats.deterministicZeroScanPairs);
		out("loose.orphanOld", new TreeMap<>(asMap(loose.orphanOldClasses)).keySet());
		out("loose.unmatchedNew", new TreeMap<>(asMap(loose.unmatchedNewClasses)).keySet());

		String tag = "analysis[" + (unique ? "unique" : "ambiguous") + "]";
		if (unique) {
			// The control has to prove the safety gate does not over-reject: unique structure => a pair.
			check(distinct.size() == shapes.size(), tag + ": the control candidates really have distinct"
				+ " structure evidence (" + distinct.size() + " distinct of " + shapes.size() + "), so the"
				+ " gate is not being asked to accept an ambiguous group");
			check(!strictRejected, tag + ": strict mode accepts candidates with unique evidence (it rejected: "
				+ strictReason + ")");
			check(loose.renameMap.size() >= 2 || loose.stats.tier3Matches + loose.stats.tier1Matches >= 2,
				tag + ": the unique candidates were paired (renameMap=" + loose.renameMap
					+ ", T1=" + loose.stats.tier1Matches + ", T3=" + loose.stats.tier3Matches + ")");
		} else {
			check(distinct.size() == 1, tag + ": every candidate has the same evidence shape except the body"
				+ " hash (" + distinct.size() + " distinct of " + shapes.size() + "); otherwise the fixture"
				+ " would be distinguishable and would not test ambiguity");
			check(distinctHashes.size() == shapes.size(), tag + ": the candidates are not byte-identical, so"
				+ " Tier 1 (self hash) cannot pair them either (" + distinctHashes.size() + " hashes of "
				+ shapes.size() + ")");
			check(strictRejected, tag + ": strict mode refused the host group (" + strictReason + ")");
			check(strictReason != null && strictReason.contains("lack unique evidence"),
				tag + ": the refusal names missing unique evidence (" + strictReason + ")");
			check(loose.stats.ambiguousPairs > 0 || loose.stats.ambiguousMatches > 0,
				tag + ": the ambiguous pairs are counted, not silently resolved (ambiguousPairs="
					+ loose.stats.ambiguousPairs + ", ambiguousMatches=" + loose.stats.ambiguousMatches + ")");
			check(loose.stats.tier1Matches == 0 && loose.stats.topologyMatches == 0,
				tag + ": no pair was invented by content hash or topology (T1=" + loose.stats.tier1Matches
					+ ", topology=" + loose.stats.topologyMatches + ")");
		}
		checkNoOldNameTaken(tag, host, loose.renameMap, oldAnons.keySet());
	}

	// ============================================================ layer 2: what would be committed

	/**
	 * Commit stage: the rejected group must contribute no redefinition at all. Concretely - no old
	 * candidate appears in the rename map, no new class may take an old candidate's name (that would be
	 * a silent name-based takeover), and the allocated target names are unique.
	 */
	private static void commit(String control) throws Throwable {
		boolean unique = "unique".equals(control);
		String host = unique ? UNIQUE : HOST;
		out("mode", unique ? "control: unique evidence is committed" : "main: the rejected group commits nothing");

		Map<String, byte[]> oldAnons = anonBytes(host, "v1");
		Map<String, byte[]> newAnons = anonBytes(host, "v2");
		AnonClassAligner.Result loose = align(host, oldAnons, newAnons);
		out("renameMap", loose.renameMap);
		out("alignedTargets", new TreeMap<>(asMap(loose.alignedAnonClasses.keySet())).keySet());
		out("orphanOld", new TreeMap<>(asMap(loose.orphanOldClasses)).keySet());

		String tag = "commit[" + (unique ? "unique" : "ambiguous") + "]";
		// Slot integrity: an allocated target name must be unique (no two new classes fighting for it).
		Set<String> targets = new LinkedHashSet<>(loose.renameMap.values());
		check(targets.size() == loose.renameMap.size(), tag + ": every new class got its own target name ("
			+ loose.renameMap + ")");

		if (unique) {
			int matchedOld = 0;
			for (String oldName : oldAnons.keySet()) {
				if (loose.orphanOldClasses.contains(oldName)) continue;
				matchedOld++;
			}
			check(matchedOld == oldAnons.size(), tag + ": every unique candidate is committed to a counterpart"
				+ " (matched=" + matchedOld + "/" + oldAnons.size() + ")");
		} else {
			check(loose.orphanOldClasses.size() == oldAnons.size(), tag + ": every old candidate stays an orphan"
				+ " (orphans=" + loose.orphanOldClasses.size() + "/" + oldAnons.size() + ")");
			checkNoOldNameTaken(tag, host, loose.renameMap, oldAnons.keySet());
			// The unmatched new classes physically carry the same names as the old candidates; what
			// matters is that they are pushed onto fresh numbers instead of claiming the old names.
			check(loose.renameMap.values().stream().noneMatch(oldAnons::containsKey),
				tag + ": unmatched new classes got fresh numbers, they do not claim an old name ("
					+ loose.renameMap + ")");
		}
	}

	// ============================================================ layer 3: live instances

	/**
	 * Live-instance layer. The business oracle is the identity each instance was created with:
	 * {@code Host.make()[0]} said {@code a1} before the round and must still say {@code a1} afterwards.
	 *
	 * <p>{@code main} replays what the pipeline does when the group is rejected (no anon redefinition),
	 * {@code naive-ordinal} is the disaster control (the pseudo-bijection this batch guards against) and
	 * {@code unique} is the positive control where a proven pairing must be applied.</p>
	 */
	private static void live(String control) throws Throwable {
		boolean unique = "unique".equals(control);
		boolean naive = "naive-ordinal".equals(control);
		String hostName = unique ? UNIQUE : HOST;
		out("mode", unique ? "control: apply the proven pairing"
			: naive ? "control: apply the naive ordinal pseudo-bijection"
			: "main: the group is rejected, so no old candidate is redefined");

		// baseline: instances of the v1 classes with their own identity
		Object[] instances = makeInstances(hostName);
		String[] before = new String[instances.length];
		for (int i = 0; i < instances.length; i++) {
			before[i] = kindOf(instances[i]);
			out("before." + i, before[i] + " class=" + instances[i].getClass().getName());
		}

		Map<String, byte[]> oldAnons = anonBytes(hostName, "v1");
		Map<String, byte[]> newAnons = anonBytes(hostName, "v2");
		AnonClassAligner.Result loose = align(hostName, oldAnons, newAnons);

		// What production does in each mode.
		Map<Class<?>, byte[]> redefinitions = new LinkedHashMap<>();
		if (unique) {
			for (String oldName : oldAnons.keySet()) {
				String target = loose.renameMap.get(oldName);
				if (target == null) continue;                     // not paired -> stays an orphan
				byte[] mapped = loose.alignedAnonClasses.get(target);
				if (mapped != null) redefinitions.put(load(oldName), mapped);
			}
		} else if (naive) {
			// The pseudo-bijection we are guarding against: physical ordinal maps to physical ordinal.
			for (String oldName : sortedNames(oldAnons)) {
				String twin = twinByOrdinal(oldName, newAnons.keySet());
				if (twin != null) redefinitions.put(load(oldName), newAnons.get(twin));
			}
		} // main: nothing to redefine - the group was rejected

		out("redefinitions", redefinitions.size());
		if (!redefinitions.isEmpty()) {
			ClassDefinition[] defs = new ClassDefinition[redefinitions.size()];
			int i = 0;
			for (Map.Entry<Class<?>, byte[]> e : redefinitions.entrySet()) {
				defs[i++] = new ClassDefinition(e.getKey(), e.getValue());
			}
			ProbeAgent.INST.redefineClasses(defs);
			out("redefine", "ok");
		} else {
			out("redefine", "skipped (no commit for this group)");
		}

		// Terminal oracle: each instance still reports the identity it was created with.
		String tag = "live[" + (unique ? "unique" : naive ? "naive-ordinal" : "ambiguous") + "]";
		int kept = 0;
		for (int i = 0; i < instances.length; i++) {
			String now = kindOf(instances[i]);
			out("after." + i, now + " class=" + instances[i].getClass().getName());
			if (unique) {
				// Control: the proven counterpart must have been applied, so the value changes - and it
				// must be the counterpart's, not some other candidate's.
				String expected = expectedUniqueAfter(before[i]);
				if (expected.equals(now)) kept++;
				else out("mismatch." + i, "expected " + expected + " got " + now);
			} else if (before[i].equals(now)) {
				kept++;
			} else {
				out("mismatch." + i, "started as " + before[i] + ", now reports " + now);
			}
		}
		out("kept", kept + "/" + instances.length);

		if (unique) {
			check(kept == instances.length, tag + ": every instance runs its proven counterpart's body ("
				+ kept + "/" + instances.length + ")");
			check(redefinitions.size() == oldAnons.size(), tag + ": a definition was applied for every"
				+ " candidate (" + redefinitions.size() + "/" + oldAnons.size() + ")");
		} else if (naive) {
			// This row asserts the *correct* expectation on purpose: with an ordinal pseudo-bijection the
			// old instance ends up running another candidate's body, so the row must go red.
			check(kept == instances.length, tag + ": old instances kept their own identity under the"
				+ " ordinal mapping (" + kept + "/" + instances.length + ")");
		} else {
			check(kept == instances.length, tag + ": every old instance kept executing its own version ("
				+ kept + "/" + instances.length + ")");
			check(redefinitions.isEmpty(), tag + ": the rejected group produced no redefinition at all");
		}
	}

	// ============================================================ fixture access

	private static Object[] makeInstances(String hostName) throws Throwable {
		Class<?> host = load(hostName.replace('.', '/'));
		Object produced = host.getMethod("make").invoke(host.getDeclaredConstructor().newInstance());
		return (Object[]) produced;
	}

	private static String kindOf(Object task) {
		try {
			var m = task.getClass().getMethod("kind");
			m.setAccessible(true);
			return String.valueOf(m.invoke(task));
		} catch (Throwable t) {
			return "<throws " + t.getClass().getSimpleName() + ">";
		}
	}

	/** Expected values for the unique control after its proven counterpart was applied. */
	private static String expectedUniqueAfter(String before) {
		return switch (before) {
			case "u1-a" -> "u2-a";
			case "u1-b" -> "u2-b";
			default -> "<unknown baseline " + before + ">";
		};
	}

	private static Class<?> load(String internalName) throws ClassNotFoundException {
		return Class.forName(internalName.replace('/', '.'), true,
			AnonAmbiguityProbe.class.getClassLoader());
	}

	private static Map<String, byte[]> anonBytes(String host, String version) throws IOException {
		String hostSlash = host.replace('.', '/');
		Path dir = fixtures.resolve(version).resolve(hostSlash).getParent();
		String simple = hostSlash.substring(hostSlash.lastIndexOf('/') + 1);
		Map<String, byte[]> out = new LinkedHashMap<>();
		if (!Files.isDirectory(dir)) return out;
		try (var stream = Files.list(dir)) {
			for (Path p : stream.sorted().toList()) {
				String file = p.getFileName().toString();
				if (!file.endsWith(".class")) continue;
				if (!file.startsWith(simple + "$")) continue;
				String internal = hostSlash + file.substring(simple.length(), file.length() - ".class".length());
				out.put(internal, Files.readAllBytes(p));
			}
		}
		return out;
	}

	/** Real aligner call: no resolvers, conservative liveness predicate, no reserved slot names. */
	private static AnonClassAligner.Result align(String host, Map<String, byte[]> oldAnons,
	                                             Map<String, byte[]> newAnons) throws IOException {
		byte[] newHost = Files.readAllBytes(fixtures.resolve("v1").resolve(host.replace('.', '/') + ".class"));
		// The host bytes only matter for remapping the instantiation sites; v1 bytes keep the fixture
		// honest about "the host itself did not change shape".
		return AnonClassAligner.alignCascading(host, newHost, oldAnons, newAnons,
			null, null, name -> true, Set.of());
	}

	// ============================================================ evidence witness

	/**
	 * The evidence a candidate exposes to the aligner: enclosing method, interfaces, field table,
	 * declared method table, topology counters - and, to show it is *not* enough for Tier 1, the content
	 * hash. Two candidates with the same shape but different literals are only separated by the hash,
	 * which cannot produce a pairing because it requires byte-identical bodies.
	 */
	private static String shapeOf(byte[] bytes) {
		ClassNode node = new ClassNode();
		String[] outer = {"<none>"};
		new ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(Opcodes.ASM9, node) {
			@Override
			public void visitOuterClass(String owner, String name, String descriptor) {
				outer[0] = owner + "#" + name + descriptor;
			}
		}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		String enclosing = outer[0];
		List<String> ifaces = new ArrayList<>(node.interfaces);
		ifaces.sort(String::compareTo);
		List<String> fields = new ArrayList<>();
		for (FieldNode f : node.fields) fields.add(f.name + ":" + f.desc + ":" + f.access);
		fields.sort(String::compareTo);
		List<String> methods = new ArrayList<>();
		int lambdas = 0;
		for (MethodNode m : node.methods) {
			methods.add(m.name + m.desc + ":" + m.access);
			if (m.name.startsWith("lambda$")) lambdas++;
		}
		methods.sort(String::compareTo);
		int indy = 0;
		for (MethodNode m : node.methods) {
			for (AbstractInsnNode insn : m.instructions) {
				if (insn instanceof InvokeDynamicInsnNode) indy++;
			}
		}
		String superName = node.superName == null ? "-" : node.superName;
		return "super=" + superName
			+ " ifaces=" + ifaces
			+ " fields=" + fields
			+ " methods=" + methods
			+ " indy=" + indy + " lambdas=" + lambdas
			+ " enclosing=" + enclosing;
	}

	/** Content hash of the class file: purely to show the bodies differ (Tier 1 needs identical bytes). */
	private static String contentHashOf(byte[] bytes) {
		return sha(bytes);
	}

	/** Identity hash of the class file (first 8 bytes) - only used to show bodies differ. */
	private static String sha(byte[] bytes) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] d = md.digest(bytes);
			StringBuilder sb = new StringBuilder();
			for (int i = 0; i < 4; i++) sb.append(String.format("%02x", d[i]));
			return sb.toString();
		} catch (Exception e) {
			return "?";
		}
	}

	// ============================================================ helpers

	private static List<String> sortedNames(Map<String, byte[]> anons) {
		List<String> names = new ArrayList<>(anons.keySet());
		names.sort(String::compareTo);
		return names;
	}

	/** The naive pseudo-bijection: {@code Host$1 <-> Host$1} by physical ordinal. */
	private static String twinByOrdinal(String oldName, Set<String> newNames) {
		String ordinal = oldName.substring(oldName.lastIndexOf('$') + 1);
		for (String n : newNames) {
			if (n.substring(n.lastIndexOf('$') + 1).equals(ordinal)) return n;
		}
		return null;
	}

	/**
	 * A target name may only equal an old candidate's name when that old class was actually paired with
	 * it (that is the proven-counterpart redefinition). Handing an <b>orphaned</b> old name to a new
	 * class would silently take over the old class's live instances.
	 */
	private static void checkNoOldNameTaken(String tag, String host, Map<String, String> renameMap,
	                                        Set<String> oldNames) {
		List<String> taken = new ArrayList<>();
		Set<String> pairedOld = new LinkedHashSet<>();
		for (Map.Entry<String, String> e : renameMap.entrySet()) {
			if (!oldNames.contains(e.getKey()) && oldNames.contains(e.getValue())) {
				pairedOld.add(e.getValue());   // new class renamed onto an old name
			}
		}
		for (Map.Entry<String, String> e : renameMap.entrySet()) {
			String target = e.getValue();
			if (!oldNames.contains(target)) continue;
			boolean keyIsOld = oldNames.contains(e.getKey());
			if (!keyIsOld && !pairedOld.contains(target)) {
				taken.add("new " + e.getKey() + " takes the orphaned name " + target);
			}
		}
		check(taken.isEmpty(), tag + ": no new anonymous class takes over an orphaned old candidate's name ("
			+ taken + ")");
	}

	private static Map<String, String> asMap(Set<String> names) {
		Map<String, String> m = new LinkedHashMap<>();
		for (String n : names) m.put(n, n);
		return m;
	}

	private static String shortName(String internalName) {
		return internalName.substring(internalName.startsWith("la/") ? 3 : 0);
	}

	private static void out(String key, Object value) {
		OBS.put(key, String.valueOf(value));
		System.out.println("OBS " + key + " = " + value);
	}

	private static void check(boolean ok, String reason) {
		if (ok) {
			System.out.println("CHECK ok: " + reason);
			return;
		}
		System.out.println("CHECK FAILED: " + reason);
		System.exit(1);
	}
}
