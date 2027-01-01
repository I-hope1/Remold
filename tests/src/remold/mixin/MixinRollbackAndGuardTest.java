package remold.mixin;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.ext.IExtensionRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for plugin-mixin rollback completeness, single-pass live-instance probing,
 * and cyclic Throwable cause traversal safety.
 */
class MixinRollbackAndGuardTest {

	@Test
	void rollbackPreReloadClearsInnerAndSelfOverlayBytes() {
		String mixinDot = "com.example.rollback.TestMixin";
		String innerDot = "com.example.rollback.TestMixin$1";
		String innerInternal = "com/example/rollback/TestMixin$1";
		byte[] dummyMixin = new byte[] {1, 2, 3};
		byte[] dummyInner = new byte[] {4, 5, 6};

		try {
			MixinBytecodeOverlay.register(mixinDot, dummyMixin);
			MixinBytecodeOverlay.register(innerDot, dummyInner);
			assertNotNull(MixinBytecodeOverlay.lookup(mixinDot));
			assertNotNull(MixinBytecodeOverlay.lookup(innerDot));

			MixinHotSwap.rollbackPreReload(
				null,
				mixinDot,
				Collections.singletonList(innerInternal),
				MixinClassInfoSync.SyncToken.EMPTY,
				null,
				null,
				true
			);

			assertNull(MixinBytecodeOverlay.lookup(mixinDot),
				"rollbackPreReload must evict self overlay bytes when overlayedSelf is true");
			assertNull(MixinBytecodeOverlay.lookup(innerDot),
				"rollbackPreReload must evict inner-class overlay bytes");

			// When overlayedSelf is false, only inner classes should be evicted.
			MixinBytecodeOverlay.register(mixinDot, dummyMixin);
			MixinBytecodeOverlay.register(innerDot, dummyInner);

			MixinHotSwap.rollbackPreReload(
				null,
				mixinDot,
				Collections.singletonList(innerInternal),
				MixinClassInfoSync.SyncToken.EMPTY,
				null,
				null,
				false
			);

			assertNotNull(MixinBytecodeOverlay.lookup(mixinDot),
				"rollbackPreReload must not evict unrelated mixin overlay bytes when overlayedSelf is false");
			assertNull(MixinBytecodeOverlay.lookup(innerDot),
				"rollbackPreReload must still evict inner-class overlay bytes");
		} finally {
			MixinBytecodeOverlay.clear(Collections.singletonList(mixinDot));
			MixinBytecodeOverlay.clear(Collections.singletonList(innerDot));
		}
	}

	@Test
	void redefineSyntheticSafelyProbesLiveInstancesOnlyOnceWhenAccepted() throws Exception {
		byte[] fixtureBytes = readClassBytes(SyntheticFixture.class);
		AtomicInteger probeCalls = new AtomicInteger();

		Instrumentation stubInst = noopInstrumentation();
		Method redefine = MixinInnerClassHotSwap.class.getDeclaredMethod(
			"redefineSyntheticSafely",
			Instrumentation.class, Class.class, String.class, byte[].class, String.class
		);
		redefine.setAccessible(true);

		try {
			MixinInnerClassHotSwap.setInstanceProbeForTest(type -> {
				probeCalls.incrementAndGet();
				return new Object[0];
			});

			redefine.invoke(null, stubInst, SyntheticFixture.class, SyntheticFixture.class.getName(),
				fixtureBytes, null);

			assertEquals(1, probeCalls.get(),
				"redefineSyntheticSafely must invoke the JVMTI instance probe at most once per accepted candidate");
		} finally {
			MixinInnerClassHotSwap.setInstanceProbeForTest(null);
		}
	}

	@Test
	void isIllegalClassLoadErrorTerminatesOnCauseCycleAndMatchesTargetError() throws Exception {
		Method check = MixinReWeaver.class.getDeclaredMethod("isIllegalClassLoadError", Throwable.class);
		check.setAccessible(true);

		Throwable selfCycle = new RuntimeException("self-cycle") {
			@Override
			public synchronized Throwable getCause() {
				return this;
			}
		};
		assertFalse((Boolean) check.invoke(null, selfCycle),
			"self-referential cause chain must terminate and return false");

		Throwable[] holder = new Throwable[2];
		holder[0] = new RuntimeException("node-a") {
			@Override
			public synchronized Throwable getCause() {
				return holder[1];
			}
		};
		holder[1] = new RuntimeException("node-b") {
			@Override
			public synchronized Throwable getCause() {
				return holder[0];
			}
		};
		assertFalse((Boolean) check.invoke(null, holder[0]),
			"multi-node cause cycle must terminate and return false");

		Throwable wrapped = new RuntimeException("outer", new IllegalClassLoadError("mixin package"));
		assertTrue((Boolean) check.invoke(null, wrapped),
			"wrapped IllegalClassLoadError must still be detected");
	}

	private static byte[] readClassBytes(Class<?> type) throws IOException {
		String resource = type.getName().replace('.', '/') + ".class";
		try (InputStream in = type.getClassLoader().getResourceAsStream(resource)) {
			assertNotNull(in, "class resource must be readable: " + resource);
			return in.readAllBytes();
		}
	}

	private static Instrumentation noopInstrumentation() {
		InvocationHandler handler = (proxy, method, args) -> {
			Class<?> rt = method.getReturnType();
			if (rt == boolean.class) return Boolean.FALSE;
			if (rt == int.class) return 0;
			if (rt == long.class) return 0L;
			return null;
		};
		return (Instrumentation) Proxy.newProxyInstance(
			MixinRollbackAndGuardTest.class.getClassLoader(),
			new Class<?>[] {Instrumentation.class},
			handler
		);
	}

	static final class SyntheticFixture {
		int value() {
			return 1;
		}
	}

	@Test
	void rollbackPreReloadReanchorsRegisteredMixinClassInfoIntoCache() throws Exception {
		String mixinDot = "com.example.rollback.ReanchorMixin";
		String mixinInternal = "com/example/rollback/ReanchorMixin";
		FakeClassInfo canonical = new FakeClassInfo(true);
		FakeClassInfo stale = new FakeClassInfo(false);
		FakeConfig config = new FakeConfig(new FakeMixinInfo(mixinDot, canonical));

		IsolatedClassInfoLoader loader = new IsolatedClassInfoLoader(MixinRollbackAndGuardTest.class.getClassLoader());
		Class<?> fakeClassInfoType = loader.loadClass("org.spongepowered.asm.mixin.transformer.ClassInfo");
		@SuppressWarnings("unchecked")
		Map<Object, Object> cache = (Map<Object, Object>) fakeClassInfoType.getField("cache").get(null);
		Class<?> processorType = loader.loadClass("remold.mixin.testfixture.IsolatedProcessor");
		Object processor = processorType.getConstructor(List.class).newInstance(Collections.singletonList(config));
		StubTransformer transformer = new StubTransformer(processor);

		// Case 1: entry was evicted from ClassInfo.cache before a failed retarget/reload.
		assertTrue(cache.isEmpty(), "precondition: ClassInfo.cache starts evicted");
		MixinHotSwap.rollbackPreReload(
			transformer,
			mixinDot,
			Collections.emptyList(),
			MixinClassInfoSync.SyncToken.EMPTY,
			null,
			null,
			true
		);
		assertSame(canonical, cache.get(mixinInternal),
			"rollbackPreReload must re-anchor registered MixinInfo.getClassInfo() after cache eviction");

		// Case 2: cache entry was lazily replaced with a plain non-mixin ClassInfo (isMixin=false).
		cache.put(mixinInternal, stale);
		MixinHotSwap.rollbackPreReload(
			transformer,
			mixinDot,
			Collections.emptyList(),
			MixinClassInfoSync.SyncToken.EMPTY,
			null,
			null,
			true
		);
		assertSame(canonical, cache.get(mixinInternal),
			"rollbackPreReload must replace stale non-mixin ClassInfo with MixinInfo.getClassInfo()");
	}

	static final class IllegalClassLoadError extends Error {
		IllegalClassLoadError(String message) {
			super(message);
		}
	}

	private static final class FakeClassInfo {
		@SuppressWarnings("unused")
		private final boolean isMixin;

		FakeClassInfo(boolean isMixin) {
			this.isMixin = isMixin;
		}
	}

	private static final class FakeMixinInfo {
		private final String className;
		private final FakeClassInfo classInfo;

		FakeMixinInfo(String className, FakeClassInfo classInfo) {
			this.className = className;
			this.classInfo = classInfo;
		}

		@SuppressWarnings("unused")
		String getClassName() {
			return this.className;
		}

		@SuppressWarnings("unused")
		FakeClassInfo getClassInfo() {
			return this.classInfo;
		}
	}

	private static final class FakeConfig {
		final List<FakeMixinInfo> mixins = new ArrayList<>();

		FakeConfig(FakeMixinInfo info) {
			this.mixins.add(info);
		}
	}

	private static final class StubTransformer implements IMixinTransformer {
		@SuppressWarnings("unused")
		final Object processor;

		StubTransformer(Object processor) {
			this.processor = processor;
		}

		@Override
		public void audit(MixinEnvironment environment) {
		}

		@Override
		public List<String> reload(String name, ClassNode classNode) {
			return Collections.emptyList();
		}

		@Override
		public boolean computeFramesForClass(MixinEnvironment environment, String name, ClassNode classNode) {
			return false;
		}

		@Override
		public byte[] transformClassBytes(String name, String transformedName, byte[] basicClass) {
			return basicClass;
		}

		@Override
		public byte[] transformClass(MixinEnvironment environment, String name, byte[] classBytes) {
			return classBytes;
		}

		@Override
		public boolean transformClass(MixinEnvironment environment, String name, ClassNode classNode) {
			return false;
		}

		@Override
		public byte[] generateClass(MixinEnvironment environment, String name) {
			return null;
		}

		@Override
		public boolean generateClass(MixinEnvironment environment, String name, ClassNode classNode) {
			return false;
		}

		@Override
		public IExtensionRegistry getExtensions() {
			return null;
		}
	}

	/**
	 * Child-first loader defining an isolated {@code ClassInfo} (with a static {@code cache} map)
	 * and a matching {@code IsolatedProcessor} so {@code MixinClassInfoRegistry.reassert} resolves
	 * the test cache without initializing Sponge Mixin's real {@code ClassInfo}.
	 */
	private static final class IsolatedClassInfoLoader extends ClassLoader {
		private static final String CLASS_INFO = "org.spongepowered.asm.mixin.transformer.ClassInfo";
		private static final String PROCESSOR = "remold.mixin.testfixture.IsolatedProcessor";

		IsolatedClassInfoLoader(ClassLoader parent) {
			super(parent);
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			synchronized (getClassLoadingLock(name)) {
				Class<?> loaded = findLoadedClass(name);
				if (loaded == null) {
					if (CLASS_INFO.equals(name)) {
						byte[] bytes = generateFakeClassInfoBytes();
						loaded = defineClass(name, bytes, 0, bytes.length);
					} else if (PROCESSOR.equals(name)) {
						byte[] bytes = generateProcessorBytes();
						loaded = defineClass(name, bytes, 0, bytes.length);
					} else {
						return super.loadClass(name, resolve);
					}
				}
				if (resolve) {
					resolveClass(loaded);
				}
				return loaded;
			}
		}

		private static byte[] generateFakeClassInfoBytes() {
			ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
			cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
				"org/spongepowered/asm/mixin/transformer/ClassInfo", null, "java/lang/Object", null);
			cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
				"cache", "Ljava/util/Map;", null, null).visitEnd();
			MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
			clinit.visitCode();
			clinit.visitTypeInsn(Opcodes.NEW, "java/util/HashMap");
			clinit.visitInsn(Opcodes.DUP);
			clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
			clinit.visitFieldInsn(Opcodes.PUTSTATIC,
				"org/spongepowered/asm/mixin/transformer/ClassInfo", "cache", "Ljava/util/Map;");
			clinit.visitInsn(Opcodes.RETURN);
			clinit.visitMaxs(0, 0);
			clinit.visitEnd();
			cw.visitEnd();
			return cw.toByteArray();
		}

		private static byte[] generateProcessorBytes() {
			ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
			cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
				"remold/mixin/testfixture/IsolatedProcessor", null, "java/lang/Object", null);
			cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
				"configs", "Ljava/util/List;", null, null).visitEnd();
			MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/util/List;)V", null, null);
			init.visitCode();
			init.visitVarInsn(Opcodes.ALOAD, 0);
			init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
			init.visitVarInsn(Opcodes.ALOAD, 0);
			init.visitVarInsn(Opcodes.ALOAD, 1);
			init.visitFieldInsn(Opcodes.PUTFIELD,
				"remold/mixin/testfixture/IsolatedProcessor", "configs", "Ljava/util/List;");
			init.visitInsn(Opcodes.RETURN);
			init.visitMaxs(0, 0);
			init.visitEnd();
			cw.visitEnd();
			return cw.toByteArray();
		}
	}
}
