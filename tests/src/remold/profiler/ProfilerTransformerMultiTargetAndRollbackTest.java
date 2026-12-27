package remold.profiler;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for {@link ProfilerTransformer} multi-hierarchy target union, null
 * {@code className} handling, and {@link DynamicProfilerAPI#toggleEntityProbe} rollback fidelity.
 */
public class ProfilerTransformerMultiTargetAndRollbackTest {

	static class BaseEntity {
		void baseWork() {
		}
	}

	static class SubEntity extends BaseEntity {
		@Override
		void baseWork() {
		}

		void subWork() {
		}
	}

	@Test
	void transformUnionsMethodsAcrossAllMatchingHierarchyEntries() throws Exception {
		ProfilerTransformer.addTargetMethod(BaseEntity.class, "baseWork");
		ProfilerTransformer.addTargetMethod(SubEntity.class, "subWork");
		try {
			byte[] raw = readClassBytes(SubEntity.class);
			String internalName = SubEntity.class.getName().replace('.', '/');
			byte[] transformed = new ProfilerTransformer().transform(
				SubEntity.class.getClassLoader(), internalName, SubEntity.class, null, raw);
			assertNotNull(transformed, "SubEntity must be instrumented");

			Set<String> profiled = findProfiledMethods(transformed);
			assertTrue(profiled.contains("baseWork"),
				"methods registered on BaseEntity must be instrumented on SubEntity");
			assertTrue(profiled.contains("subWork"),
				"methods registered on SubEntity must not be shadowed by BaseEntity match");
		} finally {
			ProfilerTransformer.clearTargetMethods(BaseEntity.class);
			ProfilerTransformer.clearTargetMethods(SubEntity.class);
		}
	}

	@Test
	void transformHandlesNullClassNameDuringRedefine() throws Exception {
		ProfilerTransformer.addTargetMethod(SubEntity.class, "subWork");
		try {
			byte[] raw = readClassBytes(SubEntity.class);
			byte[] transformed = new ProfilerTransformer().transform(
				SubEntity.class.getClassLoader(), null, SubEntity.class, null, raw);
			assertNotNull(transformed, "null className with classBeingRedefined must still transform cleanly");

			Set<String> profiled = findProfiledMethods(transformed);
			assertTrue(profiled.contains("subWork"));
		} finally {
			ProfilerTransformer.clearTargetMethods(SubEntity.class);
		}
	}

	@Test
	void failedDisableOfUnregisteredMethodDoesNotFabricateRegistration() {
		ProfilerTransformer.clearTargetMethods(SubEntity.class);
		try {
			Instrumentation fake = failingInstrumentation(SubEntity.class);
			boolean ok = DynamicProfilerAPI.toggleEntityProbe(fake, SubEntity.class, "neverEnabled", false);
			assertFalse(ok);
			assertFalse(ProfilerTransformer.hasTargetMethod(SubEntity.class, "neverEnabled"),
				"a failed disable of a method that was never enabled must not add it to targetMethods");
			assertNull(ProfilerTransformer.targetMethods.get(SubEntity.class));
		} finally {
			ProfilerTransformer.clearTargetMethods(SubEntity.class);
		}
	}

	@Test
	void failedEnableRollbackPreservesConcurrentSetForExistingTargets() {
		ProfilerTransformer.addTargetMethod(SubEntity.class, "baseWork");
		try {
			Instrumentation fake = failingInstrumentation(SubEntity.class);
			boolean ok = DynamicProfilerAPI.toggleEntityProbe(fake, SubEntity.class, "subWork", true);
			assertFalse(ok);
			Set<String> remaining = ProfilerTransformer.targetMethods.get(SubEntity.class);
			assertNotNull(remaining);
			assertTrue(remaining instanceof ConcurrentHashMap.KeySetView,
				"rolled-back targetMethods set must stay thread-safe (ConcurrentHashMap.KeySetView)");
			assertTrue(remaining.contains("baseWork"));
			assertFalse(remaining.contains("subWork"));
		} finally {
			ProfilerTransformer.clearTargetMethods(SubEntity.class);
		}
	}

	private static byte[] readClassBytes(Class<?> clazz) throws Exception {
		String resource = clazz.getName().replace('.', '/') + ".class";
		try (InputStream is = clazz.getClassLoader().getResourceAsStream(resource)) {
			assertNotNull(is, "missing class resource " + resource);
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buf = new byte[4096];
			int n;
			while ((n = is.read(buf)) >= 0) {
				out.write(buf, 0, n);
			}
			return out.toByteArray();
		}
	}

	private static Set<String> findProfiledMethods(byte[] classBytes) {
		Set<String> profiled = new HashSet<>();
		new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor,
			                                 String signature, String[] exceptions) {
				return new MethodVisitor(Opcodes.ASM9) {
					@Override
					public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean isItf) {
						if ("remold/profiler/ProfilerData".equals(owner) && "recordEntry".equals(mName)) {
							profiled.add(name);
						}
					}
				};
			}
		}, 0);
		return profiled;
	}

	private static Instrumentation failingInstrumentation(Class<?> target) {
		return (Instrumentation) Proxy.newProxyInstance(
			Instrumentation.class.getClassLoader(),
			new Class<?>[]{Instrumentation.class},
			(proxy, method, args) -> {
				switch (method.getName()) {
					case "retransformClasses":
						throw new ClassFormatError("simulated invalid class file");
					case "getAllLoadedClasses":
						return new Class<?>[]{target};
					case "isModifiableClass":
						return true;
					case "toString":
						return "fake-instrumentation";
					case "hashCode":
						return System.identityHashCode(proxy);
					case "equals":
						return proxy == args[0];
					default:
						throw new UnsupportedOperationException(method.getName());
				}
			});
	}
}
