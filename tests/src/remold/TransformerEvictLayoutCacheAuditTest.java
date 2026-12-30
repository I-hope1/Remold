package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LocalVariableAnnotationNode;
import org.objectweb.asm.tree.MethodNode;
import remold.evict.ReflectionCacheManager;
import remold.offset.LayoutPredictor;
import remold.ref.ClassHierarchyOracle;
import remold.vcs.DerivedDataCache;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回归测试：覆盖 AnnotationTransformer、ReflectionCacheManager、LayoutPredictor 与
 * DerivedDataCache 的高/中危边界缺陷修复。
 */
class TransformerEvictLayoutCacheAuditTest {

	static class ShadowBase {
		int val = 1;
	}

	static class ShadowChild extends ShadowBase {
		int val = 2;
	}

	private static final class ExposedClassWriter extends AnnotationTransformer.MyClassWriter {
		ExposedClassWriter(ClassLoader loader) {
			super(loader, 0);
		}

		String commonSuper(String t1, String t2) {
			return getCommonSuperClass(t1, t2);
		}
	}

	@Test
	void transformFirstLoadPreservesPreWeaveSourceBaselineUnderForceStaticLambda() throws Exception {
		String slashName = "remold/probe/AuditLambdaBaselineFixture";
		String dotName = slashName.replace('/', '.');
		byte[] rawBytes = buildZeroCaptureLambdaClass(slashName);
		ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {};

		boolean savedForce = RemoldAgent.FORCE_STATIC_LAMBDA;
		try {
			RemoldAgent.FORCE_STATIC_LAMBDA = true;
			byte[] transformed = new AnnotationTransformer().transform(loader, slashName, null, null, rawBytes);
			assertNotNull(transformed, "FORCE_STATIC_LAMBDA should rewrite zero-capture lambda in instance method");
			assertTrue(
				AnnotationTransformer.containsAscii(transformed, "$remold$lambdasForced".getBytes(StandardCharsets.US_ASCII)),
				"Transformed bytecode must carry forced-lambda marker"
			);

			byte[] sourceBaseline = RemoldAgent.getSourceBytecode(dotName);
			byte[] runtimeBaseline = RemoldAgent.getRuntimeBytecode(dotName);
			assertArrayEquals(rawBytes, sourceBaseline,
				"Initial source baseline must preserve original pre-weave bytes, not forced-lambda bytes");
			assertArrayEquals(transformed, runtimeBaseline,
				"Initial runtime baseline must record transformed bytes");
		} finally {
			RemoldAgent.FORCE_STATIC_LAMBDA = savedForce;
		}
	}

	@Test
	void shiftLocalsShiftsLocalVariableAnnotationSlots() {
		MethodNode mn = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "lambda$f$0", "(I)V", null, null);
		mn.maxLocals = 2;
		LabelNode start = new LabelNode();
		LabelNode end = new LabelNode();
		LocalVariableAnnotationNode vis = new LocalVariableAnnotationNode(
			Opcodes.ASM9, 0, null,
			new LabelNode[]{ start }, new LabelNode[]{ end }, new int[]{ 0 },
			"Lremold/probe/Vis;"
		);
		LocalVariableAnnotationNode invis = new LocalVariableAnnotationNode(
			Opcodes.ASM9, 0, null,
			new LabelNode[]{ start }, new LabelNode[]{ end }, new int[]{ 1 },
			"Lremold/probe/Invis;"
		);
		mn.visibleLocalVariableAnnotations = new ArrayList<>(List.of(vis));
		mn.invisibleLocalVariableAnnotations = new ArrayList<>(List.of(invis));

		AnnotationTransformer.shiftLocals(mn);

		assertEquals(List.of(1), vis.index, "visibleLocalVariableAnnotations slot must shift by +1");
		assertEquals(List.of(2), invis.index, "invisibleLocalVariableAnnotations slot must shift by +1");
		assertEquals(3, mn.maxLocals);
	}

	@Test
	void hierarchyTreeAndClassWriterGuardAgainstNullsAndCycles() {
		assertEquals(
			ClassHierarchyOracle.HierarchyCheck.UNKNOWN,
			AnnotationTransformer.HierarchyTree.checkAssignableFrom(null, "java/lang/String", null)
		);

		ClassNode a = new ClassNode();
		a.name = "remold/probe/AuditCycleA";
		a.superName = "remold/probe/AuditCycleB";
		ClassNode b = new ClassNode();
		b.name = "remold/probe/AuditCycleB";
		b.superName = "remold/probe/AuditCycleA";
		AnnotationTransformer.HierarchyTree.register(a);
		AnnotationTransformer.HierarchyTree.register(b);

		ExposedClassWriter cw = new ExposedClassWriter(getClass().getClassLoader());
		assertEquals("java/lang/Object", cw.commonSuper(null, "java/lang/String"));
		assertEquals("java/lang/Object", cw.commonSuper("java/lang/String", null));
		assertEquals("java/lang/Object", cw.commonSuper("remold/probe/AuditCycleA", "remold/probe/AuditCycleC"));
	}

	@Test
	void myClassWriterFindsLcaWithMissingUpperAncestorAndInterfaceAssignability() {
		String missingRoot = "remold/probe/AuditMissingRoot";
		String commonMid = "remold/probe/AuditCommonMid";
		String childA = "remold/probe/AuditChildA";
		String childB = "remold/probe/AuditChildB";
		String directA = "remold/probe/AuditDirectA";
		String directB = "remold/probe/AuditDirectB";
		String ifaceBase = "remold/probe/AuditIfaceBase";
		String ifaceSub = "remold/probe/AuditIfaceSub";
		String ifaceOther = "remold/probe/AuditIfaceOther";
		String implClass = "remold/probe/AuditIfaceImpl";

		ClassNode mid = new ClassNode();
		mid.name = commonMid;
		mid.superName = missingRoot;
		ClassNode a = new ClassNode();
		a.name = childA;
		a.superName = commonMid;
		ClassNode b = new ClassNode();
		b.name = childB;
		b.superName = commonMid;
		ClassNode da = new ClassNode();
		da.name = directA;
		da.superName = missingRoot;
		ClassNode db = new ClassNode();
		db.name = directB;
		db.superName = missingRoot;

		ClassNode iBase = new ClassNode();
		iBase.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT;
		iBase.name = ifaceBase;
		iBase.superName = "java/lang/Object";
		ClassNode iSub = new ClassNode();
		iSub.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT;
		iSub.name = ifaceSub;
		iSub.superName = "java/lang/Object";
		iSub.interfaces = List.of(ifaceBase);
		ClassNode iOther = new ClassNode();
		iOther.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT;
		iOther.name = ifaceOther;
		iOther.superName = "java/lang/Object";
		ClassNode impl = new ClassNode();
		impl.name = implClass;
		impl.superName = "java/lang/Object";
		impl.interfaces = List.of(ifaceSub);

		AnnotationTransformer.HierarchyTree.register(mid);
		AnnotationTransformer.HierarchyTree.register(a);
		AnnotationTransformer.HierarchyTree.register(b);
		AnnotationTransformer.HierarchyTree.register(da);
		AnnotationTransformer.HierarchyTree.register(db);
		AnnotationTransformer.HierarchyTree.register(iBase);
		AnnotationTransformer.HierarchyTree.register(iSub);
		AnnotationTransformer.HierarchyTree.register(iOther);
		AnnotationTransformer.HierarchyTree.register(impl);

		ExposedClassWriter cw = new ExposedClassWriter(getClass().getClassLoader());
		// 上游缺失祖先不应阻断已解析的公共父类匹配
		assertEquals(commonMid, cw.commonSuper(childA, childB));
		assertEquals(commonMid, cw.commonSuper(childA, commonMid));
		assertEquals(commonMid, cw.commonSuper(commonMid, childB));
		// 两个子类直接继承同一个不可解析父类时，仍可精确识别该共同直接父类
		assertEquals(missingRoot, cw.commonSuper(directA, directB));
		assertEquals(missingRoot, cw.commonSuper(directA, missingRoot));
		// 接口与实现类/子接口存在赋值关系时返回该接口，无关接口退回 Object
		assertEquals(ifaceBase, cw.commonSuper(ifaceBase, implClass));
		assertEquals(ifaceBase, cw.commonSuper(implClass, ifaceBase));
		assertEquals(ifaceBase, cw.commonSuper(ifaceBase, ifaceSub));
		assertEquals("java/lang/Object", cw.commonSuper(ifaceBase, ifaceOther));
	}

	@Test
	void reflectionCacheManagerComparesEnumAnnotationValuesByContentNotIdentity() {
		byte[] v1 = buildClassWithEnumAnnotation("remold/probe/EnumAnnFixture", "FAST", 1);
		byte[] v2BodyOnly = buildClassWithEnumAnnotation("remold/probe/EnumAnnFixture", "FAST", 2);
		byte[] v3EnumChanged = buildClassWithEnumAnnotation("remold/probe/EnumAnnFixture", "SLOW", 1);

		assertFalse(ReflectionCacheManager.hasSerializationSchemaChange(v1, v2BodyOnly),
			"Unchanged enum annotation must not trigger false-positive schema change");
		assertTrue(ReflectionCacheManager.detectMemberMetadataDrift(v1, v2BodyOnly).isEmpty(),
			"Unchanged enum parameter annotation must not trigger false-positive SIG-DRIFT");

		assertTrue(ReflectionCacheManager.hasSerializationSchemaChange(v1, v3EnumChanged),
			"Changed enum annotation value must still be detected as schema change");
		assertFalse(ReflectionCacheManager.detectMemberMetadataDrift(v1, v3EnumChanged).isEmpty(),
			"Changed enum parameter annotation value must still be reported as metadata drift");
	}

	@Test
	void layoutPredictorMatchesDeclaringClassForShadowedFieldsAndNormalizesDotKeys() throws Exception {
		byte[] baseBytes = readClassBytes(ShadowBase.class);
		byte[] childBytes = readClassBytes(ShadowChild.class);
		String baseInternal = ShadowBase.class.getName().replace('.', '/');
		String childInternal = ShadowChild.class.getName().replace('.', '/');

		LayoutPredictor.BytecodeProvider provider = name ->
			baseInternal.equals(name) ? baseBytes : childInternal.equals(name) ? childBytes : null;

		LayoutPredictor.PredictionResult res = LayoutPredictor.predictLayout(
			ShadowBase.class, baseBytes, Map.of(), provider, ignored -> Set.of(childInternal)
		);
		assertTrue(res.isComplete(), "Prediction should complete cleanly");
		assertTrue(res.driftingFields().isEmpty(),
			"Shadowed superclass field must not be compared against subclass field offset: " + res.driftingFields());
		assertTrue(res.deletedFields().isEmpty(), "No fields were deleted");

		Map<String, Long> offsets = LayoutPredictor.predictOffsets(
			ShadowChild.class.getName(),
			Map.of(ShadowChild.class.getName(), childBytes),
			provider,
			ShadowChild.class.getClassLoader()
		);
		assertNotNull(offsets, "predictOffsets must normalize dot-separated keys in newBytecodes");
		assertTrue(offsets.containsKey("val"));
	}

	@Test
	void derivedDataCacheMaxEntriesClampsAboveIntegerMaxValue() {
		String key = "remold.vcs.derived_cache_entries";
		String prev = System.getProperty(key);
		try {
			System.setProperty(key, "3000000000");
			assertEquals(Integer.MAX_VALUE, DerivedDataCache.maxEntries(),
				"Configured entries above Integer.MAX_VALUE must clamp instead of overflowing negative");
		} finally {
			if (prev == null) System.clearProperty(key);
			else System.setProperty(key, prev);
		}
	}

	private static byte[] buildZeroCaptureLambdaClass(String slashName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, slashName, null, "java/lang/Object", null);

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();

		MethodVisitor run = cw.visitMethod(Opcodes.ACC_PUBLIC, "make", "()Ljava/lang/Runnable;", null, null);
		run.visitCode();
		Handle bsm = new Handle(
			Opcodes.H_INVOKESTATIC,
			"java/lang/invoke/LambdaMetafactory",
			"metafactory",
			"(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
				+ "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
				+ "Ljava/lang/invoke/CallSite;",
			false
		);
		Handle impl = new Handle(Opcodes.H_INVOKESTATIC, slashName, "lambda$make$0", "()V", false);
		run.visitInvokeDynamicInsn("run", "()Ljava/lang/Runnable;", bsm,
			Type.getMethodType("()V"), impl, Type.getMethodType("()V"));
		run.visitInsn(Opcodes.ARETURN);
		run.visitMaxs(0, 0);
		run.visitEnd();

		MethodVisitor lam = cw.visitMethod(
			Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, "lambda$make$0", "()V", null, null);
		lam.visitCode();
		lam.visitInsn(Opcodes.RETURN);
		lam.visitMaxs(0, 0);
		lam.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildClassWithEnumAnnotation(String slashName, String enumConst, int returnValue) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, slashName, null, "java/lang/Object", null);

		AnnotationVisitor classAnn = cw.visitAnnotation("Lremold/probe/AuditAnn;", true);
		classAnn.visitEnum("mode", "Lremold/probe/AuditMode;", enumConst);
		classAnn.visitEnd();

		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "compute", "(I)I", null, null);
		AnnotationVisitor paramAnn = mv.visitParameterAnnotation(0, "Lremold/probe/AuditAnn;", true);
		paramAnn.visitEnum("mode", "Lremold/probe/AuditMode;", enumConst);
		paramAnn.visitEnd();
		mv.visitCode();
		mv.visitIntInsn(Opcodes.BIPUSH, returnValue);
		mv.visitInsn(Opcodes.IRETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] readClassBytes(Class<?> c) throws Exception {
		String res = c.getName().replace('.', '/') + ".class";
		try (InputStream is = c.getClassLoader().getResourceAsStream(res)) {
			assertNotNull(is, "Missing class resource: " + res);
			return is.readAllBytes();
		}
	}
}
