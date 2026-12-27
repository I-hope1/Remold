package remold.ref;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import remold.RemoldAgent;
import remold.util.ClassIdentity;
import remold.util.LibTool;
import remold.util.Names;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * L0: report changes to an <b>existing</b> field's initializer expression.
 *
 * <p>InitFix deliberately only patches fields added in this redefine. A changed
 * initializer on an existing field is therefore not replayed on live instances. This
 * detector makes that divergence visible with one warn per class; it never writes a
 * patch and never touches FieldLedger.</p>
 *
 * <p>It compares per-field write slices from &lt;init&gt;, not the whole constructor.
 * The PUTFIELD owner is intentionally not restricted to the class itself: a
 * double-brace anonymous class writes an inherited field as
 * {@code PUTFIELD Parent.field}.</p>
 */
public final class InitializerDrift {

	private static final String REINIT_DESC = "Lremold/annotation/RemoldReinit;";

	/**
	 * 诊断计数：L0 尝试枚举存活实例的次数。
	 *
	 * <p>只用于探针断言"大批次聚合路径不做实例枚举"；不参与任何判定。</p>
	 */
	public static final AtomicLong INSTANCE_ENUMERATIONS = new AtomicLong();

	private InitializerDrift() {
	}

	/** One warn per class per call; no-op when old bytes are unavailable. */
	public static void report(Map<String, byte[]> newBatchBytes) {
		report(newBatchBytes, null);
	}

	public static void report(Map<String, byte[]> newBatchBytes, Map<String, byte[]> oldBytesByClass) {
		report(newBatchBytes, oldBytesByClass, Map.of());
	}

	/**
	 * @param replayedFields fields that the L1 replay path already handled this round
	 *                       ({@code dot class name -> field names}); those must not be reported
	 *                       as "changed but NOT replayed".
	 */
	public static void report(Map<String, byte[]> newBatchBytes, Map<String, byte[]> oldBytesByClass,
	                          Map<String, Set<String>> replayedFields) {
		if (newBatchBytes == null || newBatchBytes.isEmpty()) return;
		Set<String> suppressed = flattenReplayed(replayedFields);
		Set<String> reinitFields = new HashSet<>();
		for (Map.Entry<String, byte[]> e : newBatchBytes.entrySet()) {
			ClassNode node = read(e.getValue());
			if (node == null) continue;
			for (FieldNode f : node.fields) {
				if (hasReinit(f)) reinitFields.add(node.name + "." + f.name);
			}
		}
		List<DriftEntry> entries = new ArrayList<>();
		for (Map.Entry<String, byte[]> e : newBatchBytes.entrySet()) {
			String className = e.getKey();
			byte[] newBytes = e.getValue();
			if (className == null || newBytes == null) continue;
			byte[] oldBytes = oldBytesByClass != null
				? oldBytesByClass.get(className) : RemoldAgent.getRuntimeBytecode(className);
			if (oldBytes == null) continue;
			Drift drift;
			try {
				drift = detectDetailed(oldBytes, newBytes, reinitFields, superChain(newBytes, newBatchBytes, oldBytesByClass));
			} catch (Throwable t) {
				continue;
			}
			if (!suppressed.isEmpty()) drift = suppress(drift, className, newBytes, suppressed);
			if (drift.changed().isEmpty() && drift.inherited().isEmpty()
				&& drift.inheritedReinit().isEmpty()) continue;

			StringBuilder text = new StringBuilder("[INIT-DRIFT] ").append(className).append(": ");
			if (!drift.inheritedReinit().isEmpty()) {
				text.append("inherited field(s) written by this class's initializer are annotated @RemoldReinit on the parent: ")
					.append(String.join(", ", drift.inheritedReinit()))
					.append(". Parent @RemoldReinit resets ALL subclass instances to the PARENT initializer;")
					.append(" it does NOT replay this class's initializer value. Do not use @RemoldReinit on inherited fields")
					.append(" when the anonymous subclass sets its own value; it will NOT be replayed — handle it"
					      + " manually (or declare the value on the subclass's own field).");
			} else if (!drift.inherited().isEmpty()) {
				text.append("inherited field initializer changed but will NOT be replayed: ")
					.append(String.join(", ", drift.inherited()))
					.append(" (default InitFix only patches added fields; it will NOT be replayed — handle it"
					      + " manually, or declare the value on the subclass's own field.)")
					.append(" Do NOT use parent @RemoldReinit: it resets all subclass instances to the parent initializer.)");
			} else {
				text.append("existing field initializer changed but will NOT be replayed: ")
					.append(String.join(", ", drift.changed()))
					.append(" (default InitFix only patches added fields; it will NOT be replayed — handle it"
					      + " manually, or annotate @RemoldReinit if a reset is intended.)");
			}
			entries.add(new DriftEntry(className, text.toString()));
		}
		if (entries.size() > 5) {
			// 大批次刻意不枚举实例：6 个类以上时 per-class JVMTI 堆遍历可能是数百毫秒，
			// 而"这一轮有 N 个类初值变化了"本身就是可行动的信号，不值得为此扫堆。
			StringBuilder summary = new StringBuilder("[INIT-DRIFT] ")
				.append(entries.size()).append(" classes have initializer drift this round")
				.append(" (aggregated; instance counts not collected, instance enumeration skipped): ");
			for (int i = 0; i < entries.size(); i++) {
				if (i > 0) summary.append("; ");
				summary.append(entries.get(i).text());
			}
			RemoldAgent.warn(summary.toString());
			return;
		}
		for (DriftEntry entry : entries) {
			// Enumerate only after drift is detected; reuse Stage B counts when available and
			// short-circuit empty classes with hasLiveInstance to skip tagging and array allocation.
			long t0 = System.nanoTime();
			int instances = -1;
			try {
				Class<?> clazz = RemoldAgent.loadedClassesMap.get(entry.className);
				if (clazz != null) {
					INSTANCE_ENUMERATIONS.incrementAndGet();
					Class<?> canonical = ClassIdentity.canonicalize(clazz);
					Integer cachedCount = StageBInstanceCache.takeCount(canonical);
					if (cachedCount != null) {
						instances = cachedCount;
					} else if (!LibTool.hasLiveInstance(canonical)) {
						instances = 0;
					} else {
						instances = LibTool.getInstances(canonical).length;
					}
				}
			} catch (Throwable ignored) {
			}
			long enumUs = (System.nanoTime() - t0) / 1_000;
			String text = entry.text + " [live instances=" + (instances < 0 ? "unknown" : instances)
				+ ", enum=" + enumUs + "us]";
			if (instances != 0) RemoldAgent.warn(text);
			else RemoldAgent.info(text);
		}
	}

	private record DriftEntry(String className, String text) {
	}

	public record Drift(List<String> changed, List<String> inherited, List<String> inheritedReinit) {
	}

	public static List<String> detect(byte[] oldBytes, byte[] newBytes) {
		// 生产语义：祖先链从"已加载类字节"解析（运行期父类一定在）。直接调用方（探针/单测）手上若有父类
		// 字节，用带 superNames 的重载显式传入，否则"继承"判定证明不了、按哨兵静默。
		Drift d = detectDetailed(oldBytes, newBytes, Set.of(), superChain(newBytes, Map.of(), Map.of()));
		List<String> all = new ArrayList<>(d.changed());
		all.addAll(d.inherited());
		all.addAll(d.inheritedReinit());
		return all;
	}

	public static Drift detectDetailed(byte[] oldBytes, byte[] newBytes, Set<String> reinitFields) {
		return detectDetailed(oldBytes, newBytes, reinitFields, Set.of());
	}

	/**
	 * @param superNames 宿主可解析的祖先链（内部名，含自身）。用来证明"这个 PUTFIELD 写的是继承字段"；
	 *                   证明不了的一律按"别人的容器"跳过，绝不猜成 inherited。
	 */
	static Drift detectDetailed(byte[] oldBytes, byte[] newBytes, Set<String> reinitFields,
	                            Set<String> superNames) {
		ClassNode oldNode = read(oldBytes);
		ClassNode newNode = read(newBytes);
		if (oldNode == null || newNode == null) return new Drift(List.of(), List.of(), List.of());

		Map<String, FieldNode> oldFields = fields(oldNode);
		Map<String, FieldNode> newFields = fields(newNode);
		WriteSlices oldScan = writeSlices(oldNode, oldFields);
		WriteSlices newScan = writeSlices(newNode, newFields);
		Map<String, Set<String>> oldSlices = oldScan.slices();
		Map<String, Set<String>> newSlices = newScan.slices();
		Map<String, Set<String>> writeOwners = new HashMap<>(oldScan.owners());
		newScan.owners().forEach((k, v) -> writeOwners.computeIfAbsent(k, x -> new LinkedHashSet<>()).addAll(v));

		List<String> changed = new ArrayList<>();
		List<String> inherited = new ArrayList<>();
		List<String> inheritedReinit = new ArrayList<>();
		Set<String> names = new HashSet<>(oldSlices.keySet());
		names.addAll(newSlices.keySet());
		for (String name : names) {
			if (name.startsWith("this$") || name.startsWith("val$")) continue;
			FieldNode oldField = oldFields.get(name);
			FieldNode newField = newFields.get(name);
			if (oldField != null && newField != null) {
				if (!oldField.desc.equals(newField.desc)) continue;
				if (isSynthetic(oldField) || isSynthetic(newField)) continue;
			}
			Set<String> oldSet = oldSlices.getOrDefault(name, Set.of());
			Set<String> newSet = newSlices.getOrDefault(name, Set.of());
			if (oldSet.isEmpty() || newSet.isEmpty()) continue;
			if (oldSet.equals(newSet)) continue;

			boolean hostDeclared = newFields.containsKey(name);
			boolean hostAnnotated = reinitFields.contains(newNode.name + "." + name);
			if (hostDeclared && hostAnnotated) continue; // explicit host-level reinit: no warning

			if (!hostDeclared) {
				// 不是本类声明的字段：只有当写它的 owner 确实是本类的祖先时才算"继承字段"。
				// 证明不了（Kotlin 捕获盒 Ref$IntRef.element、其它第三方容器）就跳过 ——
				// 那些写入根本不是"本类初值"，报成 inherited 只会误导用户去动父类。
				Set<String> owners = writeOwners.getOrDefault(name, Set.of());
				boolean inheritedWrite = false;
				boolean inheritedAnnotated = false;
				for (String owner : owners) {
					if (!superNames.contains(owner)) continue;
					inheritedWrite = true;
					for (String ancestor : superNames) {
						if (ancestor.equals(newNode.name)) continue;
						if (reinitFields.contains(ancestor + "." + name)
						    || reinitFields.contains(Names.external(ancestor) + "." + name)) {
							inheritedAnnotated = true;
							break;
						}
					}
				}
				if (!inheritedWrite) continue;
				if (inheritedAnnotated) inheritedReinit.add(name); else inherited.add(name);
				continue;
			}
			changed.add(name);
		}
		return new Drift(changed, inherited, inheritedReinit);
	}


	/**
	 * 宿主可解析的祖先链（内部名，含自身）。链在某个祖先取不到字节时就停在那里 —— 证明不了的祖先
	 * 不会让"继承"判定成立（{@link #detectDetailed} 因此只会漏报，不会误报）。
	 */
	static Set<String> superChain(byte[] hostBytes, Map<String, byte[]> newBatchBytes,
	                              Map<String, byte[]> oldBytesByClass) {
		ClassNode host = read(hostBytes);
		if (host == null) return Set.of();
		Set<String> out = new LinkedHashSet<>();
		out.add(host.name);
		String next = host.superName;
		while (next != null && out.add(next)) {
			byte[] bytes = lookupBytes(next, newBatchBytes, oldBytesByClass);
			ClassNode node = read(bytes);
			next = node == null ? null : node.superName;
		}
		return out;
	}

	private static byte[] lookupBytes(String internalName, Map<String, byte[]> newBatchBytes,
	                                   Map<String, byte[]> oldBytesByClass) {
		String dot = Names.external(internalName);
		if (newBatchBytes != null) {
			byte[] b = newBatchBytes.get(dot);
			if (b == null) b = newBatchBytes.get(internalName);
			if (b != null) return b;
		}
		if (oldBytesByClass != null) {
			byte[] b = oldBytesByClass.get(dot);
			if (b == null) b = oldBytesByClass.get(internalName);
			if (b != null) return b;
		}
		try {
			return RemoldAgent.getRuntimeBytecode(dot);
		} catch (Throwable t) {
			return null;
		}
	}

	private static ClassNode read(byte[] bytes) {
		if (bytes == null || bytes.length == 0) return null;
		try {
			ClassNode node = new ClassNode();
			new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
			return node;
		} catch (Throwable t) {
			return null;
		}
	}

	private static Map<String, FieldNode> fields(ClassNode node) {
		Map<String, FieldNode> map = new HashMap<>();
		for (FieldNode f : node.fields) {
			if ((f.access & Opcodes.ACC_STATIC) != 0) continue;
			map.put(f.name, f);
		}
		return map;
	}

	private static boolean isSynthetic(FieldNode f) {
		return (f.access & Opcodes.ACC_SYNTHETIC) != 0 || f.name.startsWith("this$") || f.name.startsWith("val$");
	}

	private static boolean hasReinit(FieldNode f) {
		if (f.visibleAnnotations != null) {
			for (var a : f.visibleAnnotations) if (REINIT_DESC.equals(a.desc)) return true;
		}
		if (f.invisibleAnnotations != null) {
			for (var a : f.invisibleAnnotations) if (REINIT_DESC.equals(a.desc)) return true;
		}
		return false;
	}

	private static String ownerOf(ClassNode node, String fieldName) {
		for (MethodNode m : node.methods) {
			if (!"<init>".equals(m.name) || m.instructions == null) continue;
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTFIELD
					&& fieldName.equals(fi.name)) return fi.owner;
			}
		}
		return null;
	}

	private static Map<String, Set<String>> slices(ClassNode node, Map<String, FieldNode> fields) {
		return writeSlices(node, fields).slices();
	}

	/**
	 * {@code 字段名 -> 写入表达式集合} 加上 {@code 字段名 -> PUTFIELD owner 集合}。
	 *
	 * <p>owner 是判"这是本类自己的字段、真继承来的字段、还是别人的容器"的唯一依据：
	 * Kotlin 把捕获的 {@code var} 包在 {@code kotlin.jvm.internal.Ref$IntRef} 里，宿主 {@code <init>} 里
	 * 可能就有写 {@code Ref$IntRef.element} 的指令，而那个字段既不属于本类也不属于任何父类。</p>
	 */
	private record WriteSlices(Map<String, Set<String>> slices, Map<String, Set<String>> owners) { }

	private static WriteSlices writeSlices(ClassNode node, Map<String, FieldNode> fields) {
		Map<String, Set<String>> out = new HashMap<>();
		Map<String, Set<String>> owners = new HashMap<>();
		for (MethodNode m : node.methods) {
			if (!"<init>".equals(m.name) || m.instructions == null) continue;
			List<AbstractInsnNode> insns = new ArrayList<>();
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				insns.add(insn);
			}
			for (int i = 0; i < insns.size(); i++) {
				AbstractInsnNode insn = insns.get(i);
				if (!(insn instanceof FieldInsnNode fi) || fi.getOpcode() != Opcodes.PUTFIELD) continue;
				if (fi.name.startsWith("this$") || fi.name.startsWith("val$")) continue;
				String slice = slice(insns, i);
				if (!slice.isEmpty()) out.computeIfAbsent(fi.name, k -> new LinkedHashSet<>()).add(slice);
				owners.computeIfAbsent(fi.name, k -> new LinkedHashSet<>()).add(fi.owner);
			}
		}
		return new WriteSlices(out, owners);
	}

	/** Collect the write expression from the previous statement boundary to the PUTFIELD. */
	static String slice(List<AbstractInsnNode> insns, int putIndex) {
		int start = putIndex;
		while (start > 0) {
			AbstractInsnNode prev = insns.get(start - 1);
			int op = prev.getOpcode();
			if (op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC
				|| op == Opcodes.RETURN || op == Opcodes.ARETURN
				|| op == Opcodes.IRETURN || op == Opcodes.LRETURN
				|| op == Opcodes.FRETURN || op == Opcodes.DRETURN
				|| op == Opcodes.ATHROW) {
				break;
			}
			if (prev instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESPECIAL
				&& "<init>".equals(mi.name)) {
				break;
			}
			start--;
		}
		StringBuilder sb = new StringBuilder();
		for (int i = start; i <= putIndex; i++) {
			if (sb.length() > 0) sb.append(';');
			sb.append(normalize(insns.get(i)));
		}
		return sb.toString();
	}

	/** Normalized text of one constructor's field-write expression (used by L1 drift detection). */
	static String writeSliceSignature(MethodNode method, AbstractInsnNode put) {
		if (method == null || method.instructions == null || put == null) return "";
		List<AbstractInsnNode> insns = new ArrayList<>();
		for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			insns.add(insn);
		}
		int index = insns.indexOf(put);
		if (index < 0) return "";
		return slice(insns, index);
	}

	/** Flatten {@code class -> fields} into {@code class.field} keys used for suppression. */
	private static Set<String> flattenReplayed(Map<String, Set<String>> replayedFields) {
		if (replayedFields == null || replayedFields.isEmpty()) return Set.of();
		Set<String> out = new HashSet<>();
		for (Map.Entry<String, Set<String>> e : replayedFields.entrySet()) {
			if (e.getKey() == null || e.getValue() == null) continue;
			for (String field : e.getValue()) {
				if (field != null) out.add(e.getKey() + "." + field);
			}
		}
		return out;
	}

	/** Drop fields that the L1 replay path already handled from the drift lists. */
	private static Drift suppress(Drift drift, String className, byte[] newBytes, Set<String> suppressed) {
		String internal = className.replace('.', '/');
		try {
			internal = new ClassReader(newBytes).getClassName();
		} catch (Throwable ignored) {
			// fall back to the key form
		}
		return new Drift(
		 suppress(drift.changed(), className, internal, suppressed),
		 suppress(drift.inherited(), className, internal, suppressed),
		 suppress(drift.inheritedReinit(), className, internal, suppressed));
	}

	private static List<String> suppress(List<String> fields, String dotName, String internalName,
	                                     Set<String> suppressed) {
		if (fields.isEmpty()) return fields;
		List<String> out = new ArrayList<>(fields.size());
		for (String field : fields) {
			if (suppressed.contains(dotName + "." + field)
			    || suppressed.contains(internalName + "." + field)) {
				continue;
			}
			out.add(field);
		}
		return out;
	}

	static String normalize(AbstractInsnNode insn) {
		int op = insn.getOpcode();
		if (insn instanceof FieldInsnNode f) return op + ":" + f.owner + "." + f.name + ":" + f.desc;
		if (insn instanceof MethodInsnNode m) return op + ":" + m.owner + "." + m.name + m.desc;
		if (insn instanceof LdcInsnNode l) return op + ":" + l.cst;
		if (insn instanceof IntInsnNode i) return op + ":" + i.operand;
		if (insn instanceof VarInsnNode v) return op + ":" + v.var;
		if (insn instanceof TypeInsnNode t) return op + ":" + t.desc;
		if (insn instanceof InvokeDynamicInsnNode d) return op + ":" + d.name + d.desc;
		return Integer.toString(op);
	}
}
