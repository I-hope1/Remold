package remold.ref;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import remold.annotation.RemoldInit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure bytecode analysis and instruction synthesis for {@link RemoldInit} (T4 explicit escape hatch,
 * {@code docs/initfix/09-hotswapinit-design.md}).
 *
 * <p>Never loads classes or invokes user code. Reuses {@link HashSemantics#reachableFrom} for
 * intra-class cycle detection against the round's target fields.</p>
 */
final class RemoldInitProducers {

	static final String ANN_DESC = Type.getDescriptor(RemoldInit.class);
	static final String METHOD_PREFIX = "remoldInit_";
	static final String SLOT_PREFIX = "$remold$initSlot$";
	static final String EVAL_PREFIX = "$remold$initEval$";

	record Producer(
	 String fieldName, String fieldDesc, boolean isStatic,
	 String methodName, String methodDesc, String returnDesc,
	 boolean takesReceiver) { }

	record ScanResult(Map<String, Producer> accepted, Map<String, String> rejected) {
		static final ScanResult EMPTY = new ScanResult(Map.of(), Map.of());
	}

	private RemoldInitProducers() { }

	/** Returns the names of all fields declared in {@code newClass} annotated with {@link RemoldInit}. */
	static Set<String> annotatedFields(ClassNode newClass) {
		if (newClass == null || newClass.fields == null || newClass.fields.isEmpty()) {
			return Set.of();
		}
		Set<String> out = null;
		for (FieldNode f : newClass.fields) {
			if (hasAnnotation(f.visibleAnnotations) || hasAnnotation(f.invisibleAnnotations)) {
				if (out == null) out = new LinkedHashSet<>();
				out.add(f.name);
			}
		}
		return out == null ? Set.of() : out;
	}

	private static boolean hasAnnotation(List<AnnotationNode> annotations) {
		if (annotations == null) return false;
		for (AnnotationNode a : annotations) {
			if (ANN_DESC.equals(a.desc)) return true;
		}
		return false;
	}

	/**
	 * Resolves and validates {@code remoldInit_<field>} producer methods for {@code candidateFields}.
	 *
	 * @param candidateFields subset of round candidates annotated with {@link RemoldInit} (after T0 filter)
	 * @param allTargetFields union of added, {@code @RemoldReinit}, and pending ledger fields for this round
	 */
	static ScanResult resolve(
	 ClassNode newClass, String className, ClassHierarchyOracle oracle,
	 Set<String> candidateFields, Set<String> allTargetFields, Map<String, FieldNode> fieldNodes) {
		if (newClass == null || candidateFields == null || candidateFields.isEmpty()) {
			return ScanResult.EMPTY;
		}
		Map<String, MethodNode> byKey = new HashMap<>();
		Map<String, List<MethodNode>> byName = new HashMap<>();
		if (newClass.methods != null) {
			for (MethodNode mn : newClass.methods) {
				byKey.put(mn.name + mn.desc, mn);
				byName.computeIfAbsent(mn.name, k -> new ArrayList<>(2)).add(mn);
			}
		}
		String receiverArgDesc = "(L" + className + ";)";
		Set<String> targets = allTargetFields == null ? Set.of() : allTargetFields;

		Map<String, Producer> accepted = new LinkedHashMap<>();
		Map<String, String> rejected = new LinkedHashMap<>();

		for (String fieldName : candidateFields) {
			FieldNode fn = fieldNodes.get(fieldName);
			if (fn == null) continue;
			boolean isStatic = (fn.access & Opcodes.ACC_STATIC) != 0;
			String expectedName = METHOD_PREFIX + fieldName;
			List<MethodNode> named = byName.getOrDefault(expectedName, Collections.emptyList());
			if (named.isEmpty()) {
				rejected.put(fieldName,
				 "@RemoldInit producer method '" + expectedName + "' not found (expected static "
				 + expectedParamsText(className, isStatic) + " returning descriptor " + fn.desc + ")");
				continue;
			}

			MethodNode zeroArg = null;
			MethodNode withReceiver = null;
			boolean duplicateSameParams = false;
			for (MethodNode mn : named) {
				int close = mn.desc.indexOf(')');
				if (close < 0) continue;
				String params = mn.desc.substring(0, close + 1);
				if ("()".equals(params)) {
					if (zeroArg != null) duplicateSameParams = true;
					zeroArg = mn;
				} else if (!isStatic && receiverArgDesc.equals(params)) {
					if (withReceiver != null) duplicateSameParams = true;
					withReceiver = mn;
				}
			}
			if (duplicateSameParams || (zeroArg != null && withReceiver != null)) {
				rejected.put(fieldName,
				 "@RemoldInit producer method '" + expectedName
				 + "' is ambiguous: multiple matching overloads exist");
				continue;
			}
			MethodNode chosen = zeroArg != null ? zeroArg : withReceiver;
			boolean takesReceiver = withReceiver != null;
			if (chosen == null) {
				rejected.put(fieldName,
				 "@RemoldInit producer method '" + expectedName + "' has incompatible parameter descriptor "
				 + "(expected " + expectedParamsText(className, isStatic) + ")");
				continue;
			}

			if ((chosen.access & Opcodes.ACC_STATIC) == 0) {
				rejected.put(fieldName,
				 "@RemoldInit producer method '" + expectedName + "' must be static");
				continue;
			}
			if ((chosen.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
				rejected.put(fieldName,
				 "@RemoldInit producer method '" + expectedName + "' must not be abstract or native");
				continue;
			}

			String retDesc = Type.getReturnType(chosen.desc).getDescriptor();
			String descErr = returnDescriptorError(fn.desc, retDesc, oracle);
			if (descErr != null) {
				rejected.put(fieldName,
				 "@RemoldInit producer method '" + expectedName + "' has " + descErr);
				continue;
			}

			String cycleErr = findCycleRead(className, chosen, byKey, targets);
			if (cycleErr != null) {
				rejected.put(fieldName,
				 "@RemoldInit producer method '" + expectedName + "' rejected (cycle): " + cycleErr);
				continue;
			}

			accepted.put(fieldName, new Producer(
			 fieldName, fn.desc, isStatic, chosen.name, chosen.desc, retDesc, takesReceiver));
		}
		return new ScanResult(accepted, rejected);
	}

	private static String expectedParamsText(String className, boolean isStatic) {
		return isStatic ? "()" : "() or (L" + className + ";)";
	}

	private static boolean isPrimitiveDesc(String desc) {
		return desc.length() == 1 && !"V".equals(desc);
	}

	private static String returnDescriptorError(String fieldDesc, String retDesc, ClassHierarchyOracle oracle) {
		if ("V".equals(retDesc)) {
			return "incompatible return descriptor V (expected " + fieldDesc + ")";
		}
		if (fieldDesc.equals(retDesc)) {
			return null;
		}
		if (isPrimitiveDesc(fieldDesc) || isPrimitiveDesc(retDesc)) {
			return "incompatible return descriptor " + retDesc
			 + " (expected exact primitive descriptor " + fieldDesc + ", no boxing/narrowing)";
		}
		// Reference types (L...; or [...): allow exact match or assignable subtype (companion emits CHECKCAST).
		if ("Ljava/lang/Object;".equals(fieldDesc)) {
			return null;
		}
		if (fieldDesc.startsWith("L") && retDesc.startsWith("L") && oracle != null) {
			String fieldInternal = Type.getType(fieldDesc).getInternalName();
			String retInternal = Type.getType(retDesc).getInternalName();
			if (oracle.isAssignableFrom(fieldInternal, retInternal)) {
				return null;
			}
		}
		return "incompatible return descriptor " + retDesc + " (not assignable to field descriptor " + fieldDesc + ")";
	}

	private static String findCycleRead(
	 String className, MethodNode seed, Map<String, MethodNode> byKey, Set<String> allTargetFields) {
		if (allTargetFields.isEmpty()) return null;
		for (MethodNode reachable : HashSemantics.reachableFrom(className, seed, byKey)) {
			if (reachable.instructions == null) continue;
			for (AbstractInsnNode n = reachable.instructions.getFirst(); n != null; n = n.getNext()) {
				if (!(n instanceof FieldInsnNode fi)) continue;
				int op = fi.getOpcode();
				if (op != Opcodes.GETFIELD && op != Opcodes.GETSTATIC) continue;
				if (className.equals(fi.owner) && allTargetFields.contains(fi.name)) {
					return "reads target field '" + fi.name + "' in " + reachable.name + "()";
				}
			}
		}
		return null;
	}

	/** Synthesizes the {@code ()V} evaluation body for a receiver-less instance producer: evaluates once into static slot. */
	static List<AbstractInsnNode> synthesizeEvalBody(
	 String className, String patchInternal, boolean hostIsInterface, Producer p, String slotName) {
		List<AbstractInsnNode> insns = new ArrayList<>(3);
		insns.add(new MethodInsnNode(
		 Opcodes.INVOKESTATIC, className, p.methodName(), p.methodDesc(), hostIsInterface));
		if (!p.fieldDesc().equals(p.returnDesc())) {
			insns.add(new TypeInsnNode(Opcodes.CHECKCAST, Type.getType(p.fieldDesc()).getInternalName()));
		}
		insns.add(new FieldInsnNode(Opcodes.PUTSTATIC, patchInternal, slotName, p.fieldDesc()));
		return insns;
	}

	/** Synthesizes the field write slice fed into {@link InitFixPatchEmitter#rewriteFieldSlice}. */
	static List<AbstractInsnNode> synthesizeFieldBody(
	 String className, String patchInternal, boolean hostIsInterface, Producer p, String slotName) {
		List<AbstractInsnNode> insns = new ArrayList<>(5);
		if (p.isStatic()) {
			insns.add(new MethodInsnNode(
			 Opcodes.INVOKESTATIC, className, p.methodName(), p.methodDesc(), hostIsInterface));
			if (!p.fieldDesc().equals(p.returnDesc())) {
				insns.add(new TypeInsnNode(Opcodes.CHECKCAST, Type.getType(p.fieldDesc()).getInternalName()));
			}
			insns.add(new FieldInsnNode(Opcodes.PUTSTATIC, className, p.fieldName(), p.fieldDesc()));
		} else if (!p.takesReceiver()) {
			insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
			insns.add(new FieldInsnNode(Opcodes.GETSTATIC, patchInternal, slotName, p.fieldDesc()));
			insns.add(new FieldInsnNode(Opcodes.PUTFIELD, className, p.fieldName(), p.fieldDesc()));
		} else {
			insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
			insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
			insns.add(new MethodInsnNode(
			 Opcodes.INVOKESTATIC, className, p.methodName(), p.methodDesc(), hostIsInterface));
			if (!p.fieldDesc().equals(p.returnDesc())) {
				insns.add(new TypeInsnNode(Opcodes.CHECKCAST, Type.getType(p.fieldDesc()).getInternalName()));
			}
			insns.add(new FieldInsnNode(Opcodes.PUTFIELD, className, p.fieldName(), p.fieldDesc()));
		}
		return insns;
	}
}
