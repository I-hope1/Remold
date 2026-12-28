package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for LambdaAligner pairing guards:
 * 1) putAnchorConflict enforced in cross-group/same-group fingerprint matching;
 * 2) distinctRegularHosts filtered during candidate selection so vetoed hosts do not shadow legal ones;
 * 3) inventedOldNames excluded from same-name slot-identity evidence in fallbackPairingAllowed;
 * 4) step2SkeletonPass respects bottom-up hasUnmatchedChild ordering.
 */
class LambdaAlignerGuardFixesTest {

	private static final Handle LAMBDA_METAFACTORY = new Handle(
		Opcodes.H_INVOKESTATIC,
		"java/lang/invoke/LambdaMetafactory",
		"metafactory",
		"(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
			+ "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
			+ "Ljava/lang/invoke/CallSite;",
		false
	);

	private static final String RUNNABLE_DESC = "Ljava/lang/Runnable;";

	@Test
	void putAnchorConflictBlocksStep1FingerprintPairing() {
		String owner = "remold/test/PutAnchorStep1Fixture";
		byte[] oldBytes = buildPutFieldLambdaClass(owner, "onSave", "lambda$init$0");
		byte[] newBytes = buildPutFieldLambdaClass(owner, "onCancel", "lambda$init$0");

		byte[] aligned = LambdaAligner.align(oldBytes, newBytes);
		LambdaAligner.AlignmentResult result = LambdaAligner.lastResultFor(owner);

		assertNotNull(result);
		String effKey = result.rawToEffKeys.get("lambda$init$0:()V");
		assertNotNull(effKey, "onCancel lambda must be tracked in rawToEffKeys");
		String renamed = effKey.substring(0, effKey.indexOf(':'));
		assertNotEquals("lambda$init$0", renamed,
			"onCancel lambda must not reuse onSave's conflicting PUT anchor slot");

		Map<String, MethodNode> methods = readMethods(aligned);
		assertTrue(methods.containsKey(renamed + "()V"), "Renamed lambda must exist in aligned class");
		assertTrue(methods.containsKey("lambda$init$0()V"), "Orphaned onSave slot must be preserved as ghost");
		assertTrue(LambdaOrphanEmitter.isGhostMethod(methods.get("lambda$init$0()V")),
			"Old onSave slot should be ghosted instead of bound to onCancel");
	}

	@Test
	void distinctRegularHostsDoesNotShadowLegalCrossGroupCandidate() {
		String owner = "remold/test/CrossHostShadowFixture";

		ClassWriter oldCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		oldCw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		addDefaultCtor(oldCw);
		addStaticHelper(oldCw, "work");
		// alphaOther sorts first alphabetically (lower callOrder), exists in both old and new.
		addHostCallingLambda(oldCw, "alphaOther", owner, "lambda$alphaOther$0");
		// targetHost exists in both old and new, initially without a lambda.
		addEmptyMethod(oldCw, "targetHost");
		// removedHost only exists in old (higher callOrder than alphaOther).
		addHostCallingLambda(oldCw, "removedHost", owner, "lambda$removedHost$0");
		addHelperCallingLambda(oldCw, "lambda$alphaOther$0", owner, "work");
		addHelperCallingLambda(oldCw, "lambda$removedHost$0", owner, "work");
		oldCw.visitEnd();

		ClassWriter newCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		newCw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		addDefaultCtor(newCw);
		addStaticHelper(newCw, "work");
		// alphaOther still exists (now without lambda), so distinctRegularHosts(targetHost, alphaOther) is true.
		addEmptyMethod(newCw, "alphaOther");
		// targetHost now holds the moved lambda from removedHost.
		addHostCallingLambda(newCw, "targetHost", owner, "lambda$targetHost$0");
		addHelperCallingLambda(newCw, "lambda$targetHost$0", owner, "work");
		newCw.visitEnd();

		LambdaAligner.align(oldCw.toByteArray(), newCw.toByteArray());
		LambdaAligner.AlignmentResult result = LambdaAligner.lastResultFor(owner);

		assertNotNull(result);
		assertEquals("lambda$removedHost$0:()V", result.rawToEffKeys.get("lambda$targetHost$0:()V"),
			"Vetoed distinct regular host alphaOther must not shadow legal cross-group candidate removedHost");
	}

	@Test
	void inventedOldNameIsNotTrustedAsSameNameEvidenceInFallback() {
		String owner = "remold/test/InventedFallbackFixture";

		ClassWriter oldCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		oldCw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		addDefaultCtor(oldCw);
		addPrivateInstanceHelper(oldCw, "helperA");
		addPrivateInstanceHelper(oldCw, "helperB");
		addInstanceHostCallingLambda(oldCw, "build", owner, "lambda$build$2");
		addInstanceHelperCallingLambda(oldCw, "lambda$build$2", owner, "helperA");
		oldCw.visitEnd();

		ClassWriter newCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		newCw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		addDefaultCtor(newCw);
		addPrivateInstanceHelper(newCw, "helperA");
		addPrivateInstanceHelper(newCw, "helperB");
		addInstanceHostCallingLambda(newCw, "build", owner, "lambda$build$2");
		addInstanceHelperCallingLambda(newCw, "lambda$build$2", owner, "helperB");
		newCw.visitEnd();

		byte[] aligned = LambdaAligner.align(
			oldCw.toByteArray(),
			newCw.toByteArray(),
			null,
			null,
			Set.of("lambda$build$2")
		);
		LambdaAligner.AlignmentResult result = LambdaAligner.lastResultFor(owner);

		assertNotNull(result);
		String effKey = result.rawToEffKeys.get("lambda$build$2:()V");
		assertNotNull(effKey, "Invented old name with disjoint helper body must be tracked");
		String renamed = effKey.substring(0, effKey.indexOf(':'));
		assertNotEquals("lambda$build$2", renamed,
			"Invented old name with disjoint helper body must be rejected and renamed");

		Map<String, MethodNode> methods = readMethods(aligned);
		assertTrue(LambdaOrphanEmitter.isGhostMethod(methods.get("lambda$build$2()V")),
			"Old invented slot should be ghosted rather than bound to unrelated helperB lambda");
	}

	@Test
	void skeletonPassDoesNotPrematurelyPairParentWithUnmatchedChild() {
		String owner = "remold/test/SkeletonChildOrderFixture";

		ClassWriter oldCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		oldCw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		addDefaultCtor(oldCw);
		addStaticHelper(oldCw, "leafA");
		addStaticHelper(oldCw, "leafB");
		addStaticHelper(oldCw, "outerTagA");
		addStaticHelper(oldCw, "outerTagB");
		addHostCallingTwoLambdas(oldCw, "build", owner, "lambda$build$0", "lambda$build$1");
		addOuterContainerLambda(oldCw, "lambda$build$0", owner, "outerTagA", "v1", "lambda$build$2");
		addOuterContainerLambda(oldCw, "lambda$build$1", owner, "outerTagB", "v2", "lambda$build$3");
		addLeafLambdaWithLiteral(oldCw, "lambda$build$2", owner, "leafA", "a1");
		addLeafLambdaWithLiteral(oldCw, "lambda$build$3", owner, "leafB", "b1");
		oldCw.visitEnd();

		ClassWriter newCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		newCw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		addDefaultCtor(newCw);
		addStaticHelper(newCw, "leafA");
		addStaticHelper(newCw, "leafB");
		addStaticHelper(newCw, "outerTagA");
		addStaticHelper(newCw, "outerTagB");
		addHostCallingTwoLambdas(newCw, "build", owner, "lambda$build$0", "lambda$build$1");
		// Containers keep their unique skeletons (outerTagA / outerTagB) with edited literals,
		// while their children swap semantics (leafB under outer0, leafA under outer1).
		addOuterContainerLambda(newCw, "lambda$build$0", owner, "outerTagA", "v1_edit", "lambda$build$2");
		addOuterContainerLambda(newCw, "lambda$build$1", owner, "outerTagB", "v2_edit", "lambda$build$3");
		addLeafLambdaWithLiteral(newCw, "lambda$build$2", owner, "leafB", "b2");
		addLeafLambdaWithLiteral(newCw, "lambda$build$3", owner, "leafA", "a2");
		newCw.visitEnd();

		byte[] aligned = LambdaAligner.align(oldCw.toByteArray(), newCw.toByteArray());
		LambdaAligner.AlignmentResult result = LambdaAligner.lastResultFor(owner);

		assertNotNull(result);
		// Children swap cleanly by callee overlap: new $2 (leafB) -> old $3, new $3 (leafA) -> old $2.
		assertEquals("lambda$build$3:()V", result.rawToEffKeys.get("lambda$build$2:()V"));
		assertEquals("lambda$build$2:()V", result.rawToEffKeys.get("lambda$build$3:()V"));
		// Parents must NOT stay bound to old slots whose child ownership disagrees.
		assertNotEquals("lambda$build$0:()V", result.rawToEffKeys.get("lambda$build$0:()V"));
		assertNotEquals("lambda$build$1:()V", result.rawToEffKeys.get("lambda$build$1:()V"));
		Map<String, MethodNode> methods = readMethods(aligned);
		assertTrue(LambdaOrphanEmitter.isGhostMethod(methods.get("lambda$build$0()V")));
		assertTrue(LambdaOrphanEmitter.isGhostMethod(methods.get("lambda$build$1()V")));
	}

	private static byte[] buildPutFieldLambdaClass(String owner, String fieldName, String lambdaName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PUBLIC, "onSave", RUNNABLE_DESC, null, null).visitEnd();
		cw.visitField(Opcodes.ACC_PUBLIC, "onCancel", RUNNABLE_DESC, null, null).visitEnd();
		addDefaultCtor(cw);
		addStaticHelper(cw, "work");

		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "init", "()V", null, null);
		mv.visitCode();
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitInvokeDynamicInsn(
			"run",
			"()" + RUNNABLE_DESC,
			LAMBDA_METAFACTORY,
			Type.getType("()V"),
			new Handle(Opcodes.H_INVOKESTATIC, owner, lambdaName, "()V", false),
			Type.getType("()V")
		);
		mv.visitFieldInsn(Opcodes.PUTFIELD, owner, fieldName, RUNNABLE_DESC);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();

		addHelperCallingLambda(cw, lambdaName, owner, "work");
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void addDefaultCtor(ClassWriter cw) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		mv.visitCode();
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static void addEmptyMethod(ClassWriter cw, String name) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, "()V", null, null);
		mv.visitCode();
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static void addStaticHelper(ClassWriter cw, String name) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, name, "()V", null, null);
		mv.visitCode();
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static void addPrivateInstanceHelper(ClassWriter cw, String name) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, name, "()V", null, null);
		mv.visitCode();
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static void addHostCallingLambda(ClassWriter cw, String hostName, String owner, String lambdaName) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, hostName, "()V", null, null);
		mv.visitCode();
		mv.visitInvokeDynamicInsn(
			"run",
			"()" + RUNNABLE_DESC,
			LAMBDA_METAFACTORY,
			Type.getType("()V"),
			new Handle(Opcodes.H_INVOKESTATIC, owner, lambdaName, "()V", false),
			Type.getType("()V")
		);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/lang/Runnable", "run", "()V", true);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static void addHostCallingTwoLambdas(ClassWriter cw, String hostName, String owner, String l1, String l2) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, hostName, "()V", null, null);
		mv.visitCode();
		for (String l : new String[]{l1, l2}) {
			mv.visitInvokeDynamicInsn(
				"run",
				"()" + RUNNABLE_DESC,
				LAMBDA_METAFACTORY,
				Type.getType("()V"),
				new Handle(Opcodes.H_INVOKESTATIC, owner, l, "()V", false),
				Type.getType("()V")
			);
			mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/lang/Runnable", "run", "()V", true);
		}
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static void addInstanceHostCallingLambda(ClassWriter cw, String hostName, String owner, String lambdaName) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, hostName, "()V", null, null);
		mv.visitCode();
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitInvokeDynamicInsn(
			"run",
			"(L" + owner + ";)" + RUNNABLE_DESC,
			LAMBDA_METAFACTORY,
			Type.getType("()V"),
			new Handle(Opcodes.H_INVOKESPECIAL, owner, lambdaName, "()V", false),
			Type.getType("()V")
		);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/lang/Runnable", "run", "()V", true);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static void addHelperCallingLambda(ClassWriter cw, String lambdaName, String owner, String helperName) {
		MethodVisitor mv = cw.visitMethod(
			Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, lambdaName, "()V", null, null);
		mv.visitCode();
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, helperName, "()V", false);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static void addInstanceHelperCallingLambda(ClassWriter cw, String lambdaName, String owner, String helperName) {
		MethodVisitor mv = cw.visitMethod(
			Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC, lambdaName, "()V", null, null);
		mv.visitCode();
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitMethodInsn(Opcodes.INVOKESPECIAL, owner, helperName, "()V", false);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static void addOuterContainerLambda(ClassWriter cw, String lambdaName, String owner,
	                                            String tagHelper, String literal, String childLambda) {
		MethodVisitor mv = cw.visitMethod(
			Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, lambdaName, "()V", null, null);
		mv.visitCode();
		mv.visitLdcInsn(literal);
		mv.visitInsn(Opcodes.POP);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, tagHelper, "()V", false);
		mv.visitInvokeDynamicInsn(
			"run",
			"()" + RUNNABLE_DESC,
			LAMBDA_METAFACTORY,
			Type.getType("()V"),
			new Handle(Opcodes.H_INVOKESTATIC, owner, childLambda, "()V", false),
			Type.getType("()V")
		);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/lang/Runnable", "run", "()V", true);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static void addLeafLambdaWithLiteral(ClassWriter cw, String lambdaName, String owner,
	                                             String leafHelper, String literal) {
		MethodVisitor mv = cw.visitMethod(
			Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, lambdaName, "()V", null, null);
		mv.visitCode();
		mv.visitLdcInsn(literal);
		mv.visitInsn(Opcodes.POP);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, leafHelper, "()V", false);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	private static Map<String, MethodNode> readMethods(byte[] bytes) {
		ClassNode cn = new ClassNode();
		new ClassReader(bytes).accept(cn, 0);
		Map<String, MethodNode> map = new HashMap<>();
		for (MethodNode mn : cn.methods) {
			map.put(mn.name + mn.desc, mn);
		}
		return map;
	}
}
