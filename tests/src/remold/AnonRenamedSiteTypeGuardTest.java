package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for {@link AnonClassAligner} renamed-declaration-site matching
 * ({@code matchRenamedAcrossScopes} and Tier 3.6 {@code matchRenamedDeclarationSites}).
 *
 * <p>Both passes must require matching {@code superName} and {@code interfaces}, consistent with
 * Tiers 1–4, 3.5, and 4.5. Otherwise, two leaf anonymous classes with different supertypes/interfaces
 * at the same enclosing method and order index share an identical empty {@code TopologySignature}
 * and compatible empty field layouts, causing a hierarchy-breaking redefinition.</p>
 */
class AnonRenamedSiteTypeGuardTest {

	private static final String HOST = "siteguard/Host";

	@Test
	void acrossScopesMustRejectDifferentInterfaces() {
		String oldName = HOST + "$work$first$1";
		String newName = HOST + "$work$second$1";

		Map<String, byte[]> oldAnons = new LinkedHashMap<>();
		oldAnons.put(oldName, anon(oldName, "java/lang/Object", new String[]{"java/lang/Runnable"}, "run", "()V", "v1"));

		Map<String, byte[]> newAnons = new LinkedHashMap<>();
		newAnons.put(newName, anon(newName, "java/lang/Object", new String[]{"java/util/concurrent/Callable"}, "call", "()Ljava/lang/Object;", "v2"));

		AnonClassAligner.Result res = align(oldAnons, newAnons);

		assertTrue(res.orphanOldClasses.contains(oldName),
			"old Runnable must remain an orphan when replaced by Callable: " + res.orphanOldClasses);
		assertNotEquals(oldName, res.renameMap.get(newName),
			"Callable must not be renamed onto old Runnable: " + res.renameMap);
		assertEquals(0, res.stats.declarationSitePairs,
			"incompatible interfaces must not count as a declaration-site pair");
	}

	@Test
	void acrossScopesMustRejectDifferentSuperclass() {
		String oldName = HOST + "$work$first$1";
		String newName = HOST + "$work$second$1";

		Map<String, byte[]> oldAnons = new LinkedHashMap<>();
		oldAnons.put(oldName, anon(oldName, "siteguard/BaseA", new String[0], "act", "()V", "v1"));

		Map<String, byte[]> newAnons = new LinkedHashMap<>();
		newAnons.put(newName, anon(newName, "siteguard/BaseB", new String[0], "act", "()V", "v2"));

		AnonClassAligner.Result res = align(oldAnons, newAnons);

		assertTrue(res.orphanOldClasses.contains(oldName),
			"old BaseA subclass must remain an orphan when replaced by BaseB subclass: " + res.orphanOldClasses);
		assertNotEquals(oldName, res.renameMap.get(newName),
			"BaseB subclass must not be renamed onto old BaseA subclass: " + res.renameMap);
		assertEquals(0, res.stats.declarationSitePairs,
			"incompatible superclass must not count as a declaration-site pair");
	}

	@Test
	void acrossScopesStillPairsMatchingSupertypeAndInterfaces() {
		String oldName = HOST + "$work$first$1";
		String newName = HOST + "$work$renamedFirst$1";

		Map<String, byte[]> oldAnons = new LinkedHashMap<>();
		oldAnons.put(oldName, anon(oldName, "java/lang/Object", new String[]{"java/lang/Runnable"}, "run", "()V", "v1"));

		Map<String, byte[]> newAnons = new LinkedHashMap<>();
		newAnons.put(newName, anon(newName, "java/lang/Object", new String[]{"java/lang/Runnable"}, "run", "()V", "v2-edited"));

		AnonClassAligner.Result res = align(oldAnons, newAnons);

		assertEquals(oldName, res.renameMap.get(newName),
			"same supertype/interfaces renamed local-var anon should still pair: " + res.renameMap);
		assertEquals(1, res.stats.declarationSitePairs,
			"legitimate rename should still record a declaration-site pair");
	}

	@Test
	void sameScopeDeclarationSitePassMustRejectDifferentInterfaces() {
		String oldName = HOST + "$1";
		String newName = HOST + "$01";

		Map<String, byte[]> oldAnons = new LinkedHashMap<>();
		oldAnons.put(oldName, anon(oldName, "java/lang/Object", new String[]{"java/lang/Runnable"}, "run", "()V", "v1"));

		Map<String, byte[]> newAnons = new LinkedHashMap<>();
		newAnons.put(newName, anon(newName, "java/lang/Object", new String[]{"java/util/concurrent/Callable"}, "call", "()Ljava/lang/Object;", "v2"));

		AnonClassAligner.Result res = align(oldAnons, newAnons);

		assertTrue(res.orphanOldClasses.contains(oldName),
			"same-scope Tier 3.6 must not pair Runnable with Callable: " + res.orphanOldClasses);
		assertNotEquals(oldName, res.renameMap.get(newName),
			"same-scope Tier 3.6 must not rename Callable onto Runnable: " + res.renameMap);
		assertEquals(0, res.stats.declarationSitePairs);
	}

	private static AnonClassAligner.Result align(Map<String, byte[]> oldAnons, Map<String, byte[]> newAnons) {
		return AnonClassAligner.align(
			HOST, null, oldAnons, newAnons,
			name -> oldAnons.get(name.replace('.', '/')),
			name -> newAnons.get(name.replace('.', '/')),
			name -> true,
			new HashSet<>());
	}

	private static byte[] anon(String name, String superName, String[] interfaces,
	                           String methodName, String methodDesc, String tag) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_FINAL | Opcodes.ACC_SUPER | Opcodes.ACC_SYNTHETIC,
			name, null, superName, interfaces);
		cw.visitNestHost(HOST);
		cw.visitOuterClass(HOST, "work", "()V");
		cw.visitInnerClass(name, null, null, Opcodes.ACC_FINAL | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC);

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(1, 1);
		ctor.visitEnd();

		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, methodName, methodDesc, null, null);
		mv.visitCode();
		if (methodDesc.endsWith("V")) {
			mv.visitLdcInsn(tag);
			mv.visitInsn(Opcodes.POP);
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(1, 1);
		} else {
			mv.visitLdcInsn(tag);
			mv.visitInsn(Opcodes.ARETURN);
			mv.visitMaxs(1, 1);
		}
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}
}
