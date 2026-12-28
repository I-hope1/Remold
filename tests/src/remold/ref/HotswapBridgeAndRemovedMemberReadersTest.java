package remold.ref;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import remold.Reflect;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class HotswapBridgeAndRemovedMemberReadersTest {

	static final class IntHolder {
		int value;
	}

	@Test
	void conditionalVolatilePutFallbackActuallyWritesField() throws Throwable {
		Method m = HotswapBridge.class.getDeclaredMethod(
		 "conditional", String[].class, String[].class, Class.class, Object.class);
		m.setAccessible(true);
		MethodHandle mh = (MethodHandle) m.invoke(
		 null,
		 new String[]{"nonExistentCasMethod"},
		 new String[]{"putIntVolatile"},
		 int.class,
		 0);

		IntHolder holder = new IntHolder();
		Field f = IntHolder.class.getDeclaredField("value");
		long off = Reflect.UNSAFE.objectFieldOffset(f);
		boolean written = (boolean) mh.invokeExact((Object) holder, off, 42);

		assertTrue(written, "Fallback volatile put handle should return true");
		assertEquals(42, holder.value, "Fallback volatile put handle must actually write the field");
	}

	@Test
	void bootstrapAncestorRejectsSelfAsAncestor() {
		MethodType callSiteType = MethodType.methodType(void.class, IntHolder.class, int.class);
		assertThrows(BootstrapMethodError.class, () -> HotswapBridge.bootstrapAncestor(
		 MethodHandles.lookup(), "value", callSiteType,
		 HotswapBridge.KIND_CONDITIONAL_ANCESTOR, Opcodes.PUTFIELD,
		 IntHolder.class, IntHolder.class, IntHolder.class));
	}

	@Test
	void unrelatedStaticMethodNotMisreportedAsIncompatibleAccessForRemovedInstanceMethod() {
		Map<String, RemovedMemberReaders.TypeInfo> preWorld = Map.of(
		 "app/A", new RemovedMemberReaders.TypeInfo("java/lang/Object", List.of(), Set.of(),
		  Set.of("run:()V"), Set.of(), Set.of(), Set.of(), false),
		 "app/B", new RemovedMemberReaders.TypeInfo("java/lang/Object", List.of(), Set.of(),
		  Set.of("run:()V"), Set.of(), Set.of(), Set.of("run:()V"), false)
		);
		Map<String, RemovedMemberReaders.TypeInfo> postWorld = Map.of(
		 "app/A", new RemovedMemberReaders.TypeInfo("java/lang/Object", List.of(), Set.of(),
		  Set.of(), Set.of(), Set.of(), Set.of(), false),
		 "app/B", new RemovedMemberReaders.TypeInfo("java/lang/Object", List.of(), Set.of(),
		  Set.of("run:()V"), Set.of(), Set.of(), Set.of("run:()V"), false)
		);
		Map<String, List<RemovedMemberReaders.Ref>> extraRefs = Map.of(
		 "app/ExtraReader", List.of(new RemovedMemberReaders.Ref("method", "app/B", "run", "()V"))
		);

		RemovedMemberReaders.Result result = RemovedMemberReaders.find(
		 preWorld, postWorld, Map.of(), extraRefs,
		 List.of(new RemovedMemberReaders.RemovedMember("app/A", "run", "()V", false, false, false)));

		assertTrue(result.incompatibleAccess().isEmpty(),
		 "Unrelated static method on app/B must not be misattributed as incompatibleAccess for app/A.run");
		assertFalse(result.hasReaders());
	}

	@Test
	void staleMethodHandleInInvokeDynamicDetectedOnStaticFlip() {
		Map<String, RemovedMemberReaders.TypeInfo> preWorld = Map.of(
		 "app/A", new RemovedMemberReaders.TypeInfo("java/lang/Object", List.of(), Set.of(),
		  Set.of("foo:()V"), Set.of(), Set.of(), Set.of("foo:()V"), false)
		);
		Map<String, RemovedMemberReaders.TypeInfo> postWorld = Map.of(
		 "app/A", new RemovedMemberReaders.TypeInfo("java/lang/Object", List.of(), Set.of(),
		  Set.of("foo:()V"), Set.of(), Set.of(), Set.of(), false)
		);

		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "app/IndyReader", null, "java/lang/Object", null);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "make", "()Ljava/lang/Runnable;", null, null);
		mv.visitCode();
		Handle metafactory = new Handle(
		 Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
		 "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
		  + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
		  + "Ljava/lang/invoke/CallSite;",
		 false);
		Handle staleStaticRef = new Handle(Opcodes.H_INVOKESTATIC, "app/A", "foo", "()V", false);
		mv.visitInvokeDynamicInsn("run", "()Ljava/lang/Runnable;", metafactory,
		 Type.getMethodType("()V"), staleStaticRef, Type.getMethodType("()V"));
		mv.visitInsn(Opcodes.ARETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();

		RemovedMemberReaders.Result result = RemovedMemberReaders.find(
		 preWorld, postWorld, Map.of("app/IndyReader", cw.toByteArray()),
		 List.of(new RemovedMemberReaders.RemovedMember("app/A", "foo", "()V", false, false, true)));

		assertEquals(1, result.incompatibleAccess().size(),
		 "Stale H_INVOKESTATIC Handle in invokedynamic bsmArgs must be detected when method flips static->instance");
	}

	@Test
	void arrayCloneCallDoesNotCauseInconclusiveWhenUserClassRemovesClone() {
		Map<String, RemovedMemberReaders.TypeInfo> preWorld = Map.of(
		 "app/MyObj", new RemovedMemberReaders.TypeInfo("java/lang/Object", List.of(), Set.of(),
		  Set.of("clone:()Ljava/lang/Object;"), Set.of(), Set.of(), Set.of(), false)
		);
		Map<String, RemovedMemberReaders.TypeInfo> postWorld = Map.of(
		 "app/MyObj", new RemovedMemberReaders.TypeInfo("java/lang/Object", List.of(), Set.of(),
		  Set.of(), Set.of(), Set.of(), Set.of(), false)
		);

		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "app/ArrayReader", null, "java/lang/Object", null);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "dup",
		 "([Ljava/lang/String;)Ljava/lang/Object;", null, null);
		mv.visitCode();
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "[Ljava/lang/String;", "clone", "()Ljava/lang/Object;", false);
		mv.visitInsn(Opcodes.ARETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();

		RemovedMemberReaders.Result result = RemovedMemberReaders.find(
		 preWorld, postWorld, Map.of("app/ArrayReader", cw.toByteArray()),
		 List.of(new RemovedMemberReaders.RemovedMember(
		  "app/MyObj", "clone", "()Ljava/lang/Object;", false, false, false)));

		assertTrue(result.isConclusiveFor("app/MyObj"),
		 "Array clone() call must not mark user class clone() removal as inconclusive");
		assertTrue(result.inconclusive().isEmpty());
		assertFalse(result.hasReaders());
	}
}
