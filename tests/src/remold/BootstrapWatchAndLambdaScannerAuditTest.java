package remold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回归测试：覆盖 RemoldAgentBootstrap、WatchPathRegistry、AgentWatchCoordinator 与
 * LambdaBytecodeScanner 的高/中危边界缺陷修复。
 */
class BootstrapWatchAndLambdaScannerAuditTest {

	@Test
	void parseExplicitPluginClassesPreservesOriginalCaseAndFiltersWildcards() {
		Set<String> parsed = RemoldAgentBootstrap.parseExplicitPluginClasses(
			"com.example.MyCustomPlugin, shortName; org.foo.BarPlugin ,  ");
		assertEquals(List.of("com.example.MyCustomPlugin", "org.foo.BarPlugin"), List.copyOf(parsed));

		assertTrue(RemoldAgentBootstrap.parseExplicitPluginClasses(null).isEmpty());
		assertTrue(RemoldAgentBootstrap.parseExplicitPluginClasses("").isEmpty());
		assertTrue(RemoldAgentBootstrap.parseExplicitPluginClasses("*").isEmpty());
		assertTrue(RemoldAgentBootstrap.parseExplicitPluginClasses("ALL").isEmpty());
	}

	@Test
	void parseBlacklistTrimsWhitespaceAndDropsEmptyEntries() {
		assertArrayEquals(new String[]{"com.foo.", "com.bar.", "org.baz."},
			RemoldAgentBootstrap.parseBlacklist(" com.foo. , , com.bar.; org.baz. "));
		assertEquals(0, RemoldAgentBootstrap.parseBlacklist(null).length);
		assertEquals(0, RemoldAgentBootstrap.parseBlacklist(" , ; ").length);
	}

	@Test
	void parseServiceDescriptorLineStripsInlineComments() {
		assertEquals("com.example.MyPlugin",
			RemoldAgentBootstrap.parseServiceDescriptorLine("  com.example.MyPlugin # trailing comment "));
		assertEquals("", RemoldAgentBootstrap.parseServiceDescriptorLine("  # full-line comment"));
		assertEquals("", RemoldAgentBootstrap.parseServiceDescriptorLine(null));
	}

	@Test
	void isProjectLocationInvalidatesCacheWhenWatchPathsChange(@TempDir Path tempDir) throws Exception {
		Path jarFile = Files.write(tempDir.resolve("watched-mod.jar"), new byte[0]);
		ProtectionDomain jarPd = new ProtectionDomain(
			new CodeSource(jarFile.toUri().toURL(), (Certificate[]) null), null);
		String source = "audit-test-watch-cache";
		try {
			WatchPathRegistry.remove(source);
			assertFalse(RemoldAgentBootstrap.isProjectLocation(jarPd),
				"Unregistered JAR should not be treated as a project location");

			WatchPathRegistry.set(source, Set.of(), Set.of(jarFile));
			assertTrue(RemoldAgentBootstrap.isProjectLocation(jarPd),
				"Registering JAR watch source must invalidate cached negative projectLocations entry");

			WatchPathRegistry.remove(source);
			assertFalse(RemoldAgentBootstrap.isProjectLocation(jarPd),
				"Removing JAR watch source must invalidate cached positive projectLocations entry");
		} finally {
			WatchPathRegistry.remove(source);
		}
	}

	@Test
	void initTransformerIsNoOpWhenInstrumentationIsNull() {
		Instrumentation savedInst = RemoldAgent.inst;
		AnnotationTransformer savedTransformer = RemoldAgent.transformer;
		try {
			RemoldAgent.inst = null;
			RemoldAgent.transformer = null;
			assertDoesNotThrow(RemoldAgentBootstrap::initTransformer);
			assertNull(RemoldAgent.transformer, "transformer must remain null when inst == null");
		} finally {
			RemoldAgent.inst = savedInst;
			RemoldAgent.transformer = savedTransformer;
		}
	}

	@Test
	void resolveSafeJarEntryBlocksZipSlipAndAllowsNestedEntries(@TempDir Path tmpDir) {
		assertNull(AgentWatchCoordinator.resolveSafeJarEntry(tmpDir, "../escape.class"));
		assertNull(AgentWatchCoordinator.resolveSafeJarEntry(tmpDir, "a/../../escape.class"));
		assertNull(AgentWatchCoordinator.resolveSafeJarEntry(tmpDir, "..\\escape.class"));
		assertNull(AgentWatchCoordinator.resolveSafeJarEntry(tmpDir, "/abs/escape.class"));
		assertNull(AgentWatchCoordinator.resolveSafeJarEntry(tmpDir, ""));
		assertNull(AgentWatchCoordinator.resolveSafeJarEntry(tmpDir, null));

		Path valid = AgentWatchCoordinator.resolveSafeJarEntry(tmpDir, "pkg/sub/Foo.class");
		assertEquals(tmpDir.toAbsolutePath().normalize().resolve("pkg").resolve("sub").resolve("Foo.class"), valid);
	}

	@Test
	void lambdaBytecodeScannerHandlesNullHostNopAndArrayLdc() {
		assertEquals(0, LambdaBytecodeScanner.paramEndSlot(null));

		MethodNode host = new MethodNode(Opcodes.ACC_PUBLIC, "run", "()V", null, null);
		VarInsnNode load = new VarInsnNode(Opcodes.ILOAD, 3);
		InsnNode nop = new InsnNode(Opcodes.NOP);
		Handle bsm = new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory",
			"metafactory", "()Ljava/lang/invoke/CallSite;", false);
		InvokeDynamicInsnNode indy = new InvokeDynamicInsnNode("run", "(I)Ljava/lang/Runnable;", bsm);
		host.instructions.add(load);
		host.instructions.add(nop);
		host.instructions.add(indy);

		assertEquals(List.of(3), LambdaBytecodeScanner.captureSlotsOf(indy, new Type[]{ Type.INT_TYPE }),
			"captureSlotsOf must skip interposed NOP instructions");

		ClassNode cn = new ClassNode();
		cn.name = "com/example/Host";
		MethodNode arrayRefMethod = new MethodNode(Opcodes.ACC_PUBLIC, "arrayRef", "()Ljava/lang/Class;", null, null);
		arrayRefMethod.instructions.add(new LdcInsnNode(Type.getType("[Lcom/example/Host$1;")));
		arrayRefMethod.instructions.add(new InsnNode(Opcodes.ARETURN));
		cn.methods.add(arrayRefMethod);

		Map<String, Set<String>> refs = LambdaBytecodeScanner.deriveAnonRefs(null, cn);
		assertEquals(Set.of("[Lcom/example/Host$1;"), refs.get("arrayRef()Ljava/lang/Class;"),
			"referencedAnonClasses must recognize anonymous class array literals in LDC");
	}
}
