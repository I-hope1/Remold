package remold.ref.migration;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import remold.annotation.RemoldMigration;
import remold.annotation.RemoldMigrationPrepare;
import remold.migration.MigrationConfig;
import remold.migration.MigrationContext;
import remold.migration.MigrationFunction;
import remold.migration.MigrationKey;
import remold.migration.MigrationResult;
import remold.migration.OldStateSnapshot;
import remold.migration.RemoldMigrations;
import remold.ref.BytecodeNormalFingerprint;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Static binder that resolves the unique Custom Migration binding for a class transition
 * from both inline {@link RemoldMigration} methods and programmatic {@link RemoldMigrations} entries
 * ({@code docs/initfix/15-custom-migration-design.md} §3).
 *
 * <p>Analysis operates purely on ASM {@link ClassNode} bytecode without triggering class loading
 * or executing user code.</p>
 */
public final class MigrationBinder {

	private static final String MIGRATION_ANN_DESC = Type.getDescriptor(RemoldMigration.class);
	private static final String PREPARE_ANN_DESC = Type.getDescriptor(RemoldMigrationPrepare.class);
	private static final String EXPECTED_METHOD_DESC = Type.getMethodDescriptor(
		Type.getType(MigrationResult.class),
		Type.getType(OldStateSnapshot.class),
		Type.getType(MigrationContext.class)
	);

	private MigrationBinder() { }

	public enum OutcomeKind {
		MATCHED,
		NO_MIGRATION,
		SCHEMA_MISMATCH,
		CONFLICTING_BINDINGS,
		INVALID_BINDING
	}

	public static final class ResolvedMigration {
		private final String fromSchema;
		private final String toSchema;
		private final Map<String, SchemaFingerprint.FieldSpec> readFields;
		private final Map<String, SchemaFingerprint.FieldSpec> writeFields;
		private final MigrationConfig config;
		private final MigrationFunction programmaticFunction;
		private final String inlineMethodName;
		private final String inlinePrepareMethodName;
		private final String inlinePlanFingerprint;

		ResolvedMigration(
			String fromSchema,
			String toSchema,
			Map<String, SchemaFingerprint.FieldSpec> readFields,
			Map<String, SchemaFingerprint.FieldSpec> writeFields,
			MigrationConfig config,
			MigrationFunction programmaticFunction,
			String inlineMethodName,
			String inlinePrepareMethodName,
			String inlinePlanFingerprint
		) {
			this.fromSchema = fromSchema;
			this.toSchema = toSchema;
			this.readFields = Collections.unmodifiableMap(readFields);
			this.writeFields = Collections.unmodifiableMap(writeFields);
			this.config = config;
			this.programmaticFunction = programmaticFunction;
			this.inlineMethodName = inlineMethodName;
			this.inlinePrepareMethodName = inlinePrepareMethodName;
			this.inlinePlanFingerprint = inlinePlanFingerprint;
		}

		public String fromSchema() { return fromSchema; }
		public String toSchema() { return toSchema; }
		public Map<String, SchemaFingerprint.FieldSpec> readFields() { return readFields; }
		public Map<String, SchemaFingerprint.FieldSpec> writeFields() { return writeFields; }
		public MigrationConfig config() { return config; }
		public boolean isInline() { return inlineMethodName != null; }
		public MigrationFunction programmaticFunction() { return programmaticFunction; }
		public String inlineMethodName() { return inlineMethodName; }
		public String inlinePrepareMethodName() { return inlinePrepareMethodName; }
		public String inlinePlanFingerprint() { return inlinePlanFingerprint; }
	}

	public static final class BindResult {
		private final OutcomeKind kind;
		private final ResolvedMigration binding;
		private final String fromSchema;
		private final String toSchema;
		private final String reason;

		private BindResult(OutcomeKind kind, ResolvedMigration binding,
		                   String fromSchema, String toSchema, String reason) {
			this.kind = kind;
			this.binding = binding;
			this.fromSchema = fromSchema;
			this.toSchema = toSchema;
			this.reason = reason;
		}

		public OutcomeKind kind() { return kind; }
		public ResolvedMigration binding() { return binding; }
		public String fromSchema() { return fromSchema; }
		public String toSchema() { return toSchema; }
		public String reason() { return reason; }
	}

	public static BindResult resolve(
		ClassLoader loader,
		String binaryClassName,
		byte[] oldBytes,
		byte[] newBytes,
		Function<String, byte[]> superResolver
	) {
		String fromSchema = SchemaFingerprint.compute(oldBytes, superResolver);
		String toSchema = SchemaFingerprint.compute(newBytes, superResolver);
		Map<String, SchemaFingerprint.FieldSpec> oldHierarchy =
			SchemaFingerprint.extractHierarchyInstanceFields(oldBytes, superResolver);
		SchemaFingerprint.FieldDiff diff = SchemaFingerprint.diffDeclaredInstanceFields(oldBytes, newBytes);

		List<ResolvedMigration> matched = new ArrayList<>();
		boolean sawSchemaMismatch = false;
		String mismatchDetail = null;

		// 1. Inspect inline @RemoldMigration static methods in newBytes.
		ClassNode newCn = new ClassNode();
		new ClassReader(newBytes).accept(newCn, 0);
		String prepareMethod = findPrepareMethod(newCn);
		if (prepareMethod != null && prepareMethod.startsWith("ERROR:")) {
			return new BindResult(OutcomeKind.INVALID_BINDING, null, fromSchema, toSchema,
				prepareMethod.substring("ERROR:".length()));
		}
		MethodNode prepareNode = prepareMethod == null ? null : findPrepareMethodNode(newCn, prepareMethod);

		for (MethodNode mn : newCn.methods) {
			AnnotationNode ann = findAnnotation(mn, MIGRATION_ANN_DESC);
			if (ann == null) continue;

			// Validate static signature & linkability.
			if ((mn.access & Opcodes.ACC_STATIC) == 0
				|| (mn.access & Opcodes.ACC_ABSTRACT) != 0
				|| (mn.access & Opcodes.ACC_NATIVE) != 0) {
				return new BindResult(OutcomeKind.INVALID_BINDING, null, fromSchema, toSchema,
					"Inline @RemoldMigration method " + mn.name + " must be static, non-abstract, non-native");
			}
			if (!EXPECTED_METHOD_DESC.equals(mn.desc)) {
				return new BindResult(OutcomeKind.INVALID_BINDING, null, fromSchema, toSchema,
					"Inline @RemoldMigration method " + mn.name + " has invalid descriptor " + mn.desc
						+ " (expected " + EXPECTED_METHOD_DESC + ")");
			}

			String reqFrom = stringVal(ann, "fromSchema", "");
			String reqTo = stringVal(ann, "toSchema", "");
			if (!reqFrom.isEmpty() && !reqFrom.equals(fromSchema)) {
				sawSchemaMismatch = true;
				mismatchDetail = "Inline @RemoldMigration " + mn.name + " fromSchema mismatch";
				continue;
			}
			if (!reqTo.isEmpty() && !reqTo.equals(toSchema)) {
				sawSchemaMismatch = true;
				mismatchDetail = "Inline @RemoldMigration " + mn.name + " toSchema mismatch";
				continue;
			}

			List<String> readsDecl = stringListVal(ann, "reads");
			List<String> writesDecl = stringListVal(ann, "writes");
			if (writesDecl.isEmpty()) {
				return new BindResult(OutcomeKind.INVALID_BINDING, null, fromSchema, toSchema,
					"Inline @RemoldMigration method " + mn.name + " must declare at least one write target");
			}

			Map<String, SchemaFingerprint.FieldSpec> resolvedReads = matchReadDecls(readsDecl, oldHierarchy);
			if (resolvedReads == null) {
				sawSchemaMismatch = true;
				mismatchDetail = "Inline @RemoldMigration " + mn.name + " reads do not match old schema";
				continue;
			}
			Map<String, SchemaFingerprint.FieldSpec> resolvedWrites = matchWriteDecls(writesDecl, diff.added());
			if (resolvedWrites == null) {
				sawSchemaMismatch = true;
				mismatchDetail = "Inline @RemoldMigration " + mn.name
					+ " writes do not match newly added fields in target schema";
				continue;
			}
			String shadowed = findShadowedSuperField(resolvedWrites.keySet(), diff.oldFields(), oldHierarchy);
			if (shadowed != null) {
				return new BindResult(OutcomeKind.INVALID_BINDING, null, fromSchema, toSchema,
					"Target write field '" + shadowed + "' shadows an inherited superclass field (PH-X03 forbidden)");
			}

			// Cycle check: inline migration must not GETFIELD target write fields on its own class.
			String cycleField = findTargetFieldCycle(newCn, mn, resolvedWrites.keySet());
			if (cycleField != null) {
				return new BindResult(OutcomeKind.INVALID_BINDING, null, fromSchema, toSchema,
					"Inline @RemoldMigration method " + mn.name + " reads target write field '"
						+ cycleField + "' (cycle forbidden)");
			}

			MigrationConfig cfg = MigrationConfig.builder()
				.chunked(boolVal(ann, "chunked", false))
				.timeoutMs(longVal(ann, "timeoutMs", MigrationConfig.DEFAULT_TIMEOUT_MS))
				.maxRetries(intVal(ann, "maxRetries", MigrationConfig.DEFAULT_MAX_RETRIES))
				.build();

			String inlineFp = computeInlinePlanFingerprint(
				newCn, mn, prepareNode, resolvedReads, resolvedWrites
			);
			matched.add(new ResolvedMigration(
				fromSchema, toSchema, resolvedReads, resolvedWrites, cfg, null, mn.name, prepareMethod, inlineFp
			));
		}

		// 2. Inspect programmatic RemoldMigrations registry entries (weak-keyed by ClassLoader).
		List<RemoldMigrations.RegisteredMigration> registered = RemoldMigrations.lookup(loader, binaryClassName);
		for (RemoldMigrations.RegisteredMigration entry : registered) {
			MigrationKey key = entry.key();
			if (!key.fromSchema().equals(fromSchema) || !key.toSchema().equals(toSchema)) {
				sawSchemaMismatch = true;
				mismatchDetail = "Programmatic migration schema fingerprint mismatch (expected "
					+ fromSchema + " -> " + toSchema + ", registered " + key + ")";
				continue;
			}
			Map<String, SchemaFingerprint.FieldSpec> resolvedReads = key.reads().isEmpty()
				? new LinkedHashMap<>(oldHierarchy)
				: matchReadDecls(new ArrayList<>(key.reads()), oldHierarchy);
			if (resolvedReads == null) {
				return new BindResult(OutcomeKind.INVALID_BINDING, null, fromSchema, toSchema,
					"Programmatic migration reads do not match old schema");
			}
			Map<String, SchemaFingerprint.FieldSpec> resolvedWrites = key.writes().isEmpty()
				? new LinkedHashMap<>(diff.added())
				: matchWriteDecls(new ArrayList<>(key.writes()), diff.added());
			if (resolvedWrites == null || resolvedWrites.isEmpty()) {
				return new BindResult(OutcomeKind.INVALID_BINDING, null, fromSchema, toSchema,
					"Programmatic migration writes do not match newly added fields");
			}
			String shadowed = findShadowedSuperField(resolvedWrites.keySet(), diff.oldFields(), oldHierarchy);
			if (shadowed != null) {
				return new BindResult(OutcomeKind.INVALID_BINDING, null, fromSchema, toSchema,
					"Target write field '" + shadowed + "' shadows an inherited superclass field (PH-X03 forbidden)");
			}
			matched.add(new ResolvedMigration(
				fromSchema, toSchema, resolvedReads, resolvedWrites, entry.config(), entry.function(), null, null, null
			));
		}

		if (matched.size() > 1) {
			return new BindResult(OutcomeKind.CONFLICTING_BINDINGS, null, fromSchema, toSchema,
				"Multiple (" + matched.size() + ") migration bindings matched " + binaryClassName
					+ " (" + fromSchema + " -> " + toSchema + "); fail-closed");
		}
		if (matched.size() == 1) {
			return new BindResult(OutcomeKind.MATCHED, matched.get(0), fromSchema, toSchema, "");
		}
		if (sawSchemaMismatch) {
			return new BindResult(OutcomeKind.SCHEMA_MISMATCH, null, fromSchema, toSchema, mismatchDetail);
		}
		return new BindResult(OutcomeKind.NO_MIGRATION, null, fromSchema, toSchema, "");
	}

	private static String findShadowedSuperField(
		Set<String> writeNames,
		Map<String, SchemaFingerprint.FieldSpec> oldDeclared,
		Map<String, SchemaFingerprint.FieldSpec> oldHierarchy
	) {
		for (String name : writeNames) {
			if (!oldDeclared.containsKey(name) && oldHierarchy.containsKey(name)) {
				return name;
			}
		}
		return null;
	}

	private static Map<String, SchemaFingerprint.FieldSpec> matchReadDecls(
		List<String> decls, Map<String, SchemaFingerprint.FieldSpec> oldFields
	) {
		Map<String, SchemaFingerprint.FieldSpec> out = new LinkedHashMap<>();
		for (String d : decls) {
			int sep = d.indexOf(':');
			if (sep <= 0 || sep == d.length() - 1) return null;
			String name = d.substring(0, sep);
			String desc = d.substring(sep + 1);
			SchemaFingerprint.FieldSpec spec = oldFields.get(name);
			if (spec == null || !spec.desc().equals(desc)) return null;
			out.put(name, spec);
		}
		return out;
	}

	private static Map<String, SchemaFingerprint.FieldSpec> matchWriteDecls(
		List<String> decls, Map<String, SchemaFingerprint.FieldSpec> addedFields
	) {
		Map<String, SchemaFingerprint.FieldSpec> out = new LinkedHashMap<>();
		for (String d : decls) {
			int sep = d.indexOf(':');
			if (sep <= 0 || sep == d.length() - 1) return null;
			String name = d.substring(0, sep);
			String desc = d.substring(sep + 1);
			SchemaFingerprint.FieldSpec spec = addedFields.get(name);
			if (spec == null || !spec.desc().equals(desc)) return null;
			out.put(name, spec);
		}
		return out;
	}

	private static String findPrepareMethod(ClassNode cn) {
		String found = null;
		for (MethodNode mn : cn.methods) {
			if (findAnnotation(mn, PREPARE_ANN_DESC) == null) continue;
			if ((mn.access & Opcodes.ACC_STATIC) == 0
				|| (mn.access & Opcodes.ACC_ABSTRACT) != 0
				|| (mn.access & Opcodes.ACC_NATIVE) != 0) {
				return "ERROR:@RemoldMigrationPrepare method " + mn.name + " must be static, non-abstract, non-native";
			}
			Type mt = Type.getMethodType(mn.desc);
			if (mt.getArgumentTypes().length != 0
				|| (mt.getReturnType().getSort() != Type.OBJECT && mt.getReturnType().getSort() != Type.ARRAY)) {
				return "ERROR:@RemoldMigrationPrepare method " + mn.name
					+ " must take 0 arguments and return a reference type";
			}
			if (found != null) {
				return "ERROR:Multiple @RemoldMigrationPrepare methods declared on " + cn.name;
			}
			found = mn.name;
		}
		return found;
	}

	private static MethodNode findPrepareMethodNode(ClassNode cn, String name) {
		for (MethodNode mn : cn.methods) {
			if (name.equals(mn.name) && findAnnotation(mn, PREPARE_ANN_DESC) != null) {
				return mn;
			}
		}
		return null;
	}

	/**
	 * Computes a canonical SHA-256 fingerprint of an inline migration plan covering:
	 * entry method + optional {@code @RemoldMigrationPrepare} method + all transitively reachable
	 * same-class callees (including invokedynamic/lambda bootstrap targets) + declared reads/writes.
	 * Debug attributes (line numbers, local variable names) and edits to unrelated methods do not
	 * perturb the fingerprint.
	 */
	private static String computeInlinePlanFingerprint(
		ClassNode cn,
		MethodNode entry,
		MethodNode prepareMethod,
		Map<String, SchemaFingerprint.FieldSpec> readFields,
		Map<String, SchemaFingerprint.FieldSpec> writeFields
	) {
		Map<String, MethodNode> byKey = new HashMap<>();
		for (MethodNode m : cn.methods) {
			byKey.put(m.name + m.desc, m);
		}
		Map<String, MethodNode> reachable = new HashMap<>();
		Deque<MethodNode> queue = new ArrayDeque<>();
		enqueueMethod(entry, reachable, queue);
		if (prepareMethod != null) {
			enqueueMethod(prepareMethod, reachable, queue);
		}

		while (!queue.isEmpty()) {
			MethodNode cur = queue.poll();
			if (cur.instructions == null) continue;
			for (AbstractInsnNode insn = cur.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof MethodInsnNode mi) {
					if (cn.name.equals(mi.owner)) {
						enqueueMethod(byKey.get(mi.name + mi.desc), reachable, queue);
					}
				} else if (insn instanceof InvokeDynamicInsnNode indy) {
					collectHandleTarget(indy.bsm, cn.name, byKey, reachable, queue);
					if (indy.bsmArgs != null) {
						for (Object arg : indy.bsmArgs) {
							collectConstantTargets(arg, cn.name, byKey, reachable, queue);
						}
					}
				} else if (insn instanceof LdcInsnNode ldc) {
					collectConstantTargets(ldc.cst, cn.name, byKey, reachable, queue);
				}
			}
		}

		List<MethodNode> sortedMethods = new ArrayList<>(reachable.values());
		sortedMethods.sort(Comparator.comparing((MethodNode m) -> m.name).thenComparing(m -> m.desc));

		StringBuilder sb = new StringBuilder();
		sb.append("entry=").append(entry.name).append(entry.desc).append('\n');
		sb.append("prepare=").append(prepareMethod == null ? "<none>" : prepareMethod.name + prepareMethod.desc).append('\n');

		List<String> reads = new ArrayList<>(readFields.size());
		for (SchemaFingerprint.FieldSpec fs : readFields.values()) reads.add(fs.signature());
		Collections.sort(reads);
		for (String r : reads) sb.append("read=").append(r).append('\n');

		List<String> writes = new ArrayList<>(writeFields.size());
		for (SchemaFingerprint.FieldSpec fs : writeFields.values()) writes.add(fs.signature());
		Collections.sort(writes);
		for (String w : writes) sb.append("write=").append(w).append('\n');

		for (MethodNode m : sortedMethods) {
			sb.append("body|").append(m.name).append(m.desc).append('=')
				.append(BytecodeNormalFingerprint.ofMethod(m)).append('\n');
		}
		return BytecodeNormalFingerprint.sha256Hex(sb.toString());
	}

	private static void enqueueMethod(MethodNode mn, Map<String, MethodNode> reachable, Deque<MethodNode> queue) {
		if (mn == null) return;
		String key = mn.name + mn.desc;
		if (reachable.putIfAbsent(key, mn) == null) {
			queue.add(mn);
		}
	}

	private static void collectHandleTarget(
		Handle h, String ownerInternal, Map<String, MethodNode> byKey,
		Map<String, MethodNode> reachable, Deque<MethodNode> queue
	) {
		if (h != null && ownerInternal.equals(h.getOwner())) {
			enqueueMethod(byKey.get(h.getName() + h.getDesc()), reachable, queue);
		}
	}

	private static void collectConstantTargets(
		Object cst, String ownerInternal, Map<String, MethodNode> byKey,
		Map<String, MethodNode> reachable, Deque<MethodNode> queue
	) {
		if (cst instanceof Handle h) {
			collectHandleTarget(h, ownerInternal, byKey, reachable, queue);
		} else if (cst instanceof ConstantDynamic cd) {
			collectHandleTarget(cd.getBootstrapMethod(), ownerInternal, byKey, reachable, queue);
			int count = cd.getBootstrapMethodArgumentCount();
			for (int i = 0; i < count; i++) {
				collectConstantTargets(cd.getBootstrapMethodArgument(i), ownerInternal, byKey, reachable, queue);
			}
		}
	}

	/** Walks same-class call graph from {@code entry} to detect any GETFIELD reading a target write field. */
	private static String findTargetFieldCycle(ClassNode cn, MethodNode entry, Set<String> targetFields) {
		Map<String, MethodNode> byKey = new HashMap<>();
		for (MethodNode m : cn.methods) {
			byKey.put(m.name + m.desc, m);
		}
		Set<String> visited = new HashSet<>();
		Deque<MethodNode> queue = new ArrayDeque<>();
		queue.add(entry);
		visited.add(entry.name + entry.desc);

		while (!queue.isEmpty()) {
			MethodNode cur = queue.poll();
			if (cur.instructions == null) continue;
			for (AbstractInsnNode insn = cur.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn.getOpcode() == Opcodes.GETFIELD && insn instanceof FieldInsnNode) {
					FieldInsnNode fi = (FieldInsnNode) insn;
					if (cn.name.equals(fi.owner) && targetFields.contains(fi.name)) {
						return fi.name;
					}
				} else if (insn instanceof MethodInsnNode) {
					MethodInsnNode mi = (MethodInsnNode) insn;
					if (cn.name.equals(mi.owner)) {
						String key = mi.name + mi.desc;
						if (visited.add(key)) {
							MethodNode callee = byKey.get(key);
							if (callee != null) queue.add(callee);
						}
					}
				}
			}
		}
		return null;
	}

	private static AnnotationNode findAnnotation(MethodNode mn, String desc) {
		if (mn.visibleAnnotations != null) {
			for (AnnotationNode a : mn.visibleAnnotations) {
				if (desc.equals(a.desc)) return a;
			}
		}
		return null;
	}

	private static Object annValue(AnnotationNode ann, String key) {
		if (ann.values == null) return null;
		for (int i = 0; i + 1 < ann.values.size(); i += 2) {
			if (key.equals(ann.values.get(i))) return ann.values.get(i + 1);
		}
		return null;
	}

	private static String stringVal(AnnotationNode ann, String key, String def) {
		Object v = annValue(ann, key);
		return v instanceof String ? (String) v : def;
	}

	private static boolean boolVal(AnnotationNode ann, String key, boolean def) {
		Object v = annValue(ann, key);
		return v instanceof Boolean ? (Boolean) v : def;
	}

	private static long longVal(AnnotationNode ann, String key, long def) {
		Object v = annValue(ann, key);
		return v instanceof Number ? ((Number) v).longValue() : def;
	}

	private static int intVal(AnnotationNode ann, String key, int def) {
		Object v = annValue(ann, key);
		return v instanceof Number ? ((Number) v).intValue() : def;
	}

	private static List<String> stringListVal(AnnotationNode ann, String key) {
		Object v = annValue(ann, key);
		if (!(v instanceof List<?>)) return Collections.emptyList();
		List<?> raw = (List<?>) v;
		List<String> out = new ArrayList<>(raw.size());
		for (Object item : raw) {
			if (item instanceof String) out.add((String) item);
		}
		return out;
	}
}
