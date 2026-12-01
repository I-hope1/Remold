package mxat;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.launch.platform.container.IContainerHandle;
import org.spongepowered.asm.service.IClassBytecodeProvider;
import org.spongepowered.asm.service.IClassProvider;
import org.spongepowered.asm.service.IClassTracker;
import org.spongepowered.asm.service.IMixinAuditTrail;
import org.spongepowered.asm.service.ITransformer;
import org.spongepowered.asm.service.ITransformerProvider;
import org.spongepowered.asm.service.MixinServiceAbstract;

/**
 * Test-side Mixin host service: the smallest honest {@code IMixinService} that lets the real Mixin transformer run
 * in a plain offline JVM.
 *
 * <p>Why this exists: {@code mixin-0.8.5.jar} ships only launch-platform services ({@code MixinServiceLaunchWrapper},
 * {@code MixinServiceModLauncher}); both need LaunchWrapper or ModLauncher to construct, so {@code MixinBootstrap.init()}
 * throws {@code ServiceNotAvailableError} and no {@code MixinTransformer} - hence no {@code @At} parser - ever exists.
 * Without a transformer this carrier cannot judge an injection point at all.</p>
 *
 * <p>What this service is <b>not</b>: it does not stand in for the mixin engine. It only serves bytes, classes and
 * resources; the weaving is done by Mixin's own {@code MixinTransformer}, so {@code @At} is parsed by the real code.</p>
 *
 * <p>Configuration comes from system properties so the carrier can point it at a directory per row:
 * {@code mxat.resources} (class files + mixin configs) and {@code mxat.classpath} (extra {@code URL}s).</p>
 */
public final class TestMixinService extends MixinServiceAbstract {

	static final List<String> LOADED = Collections.synchronizedList(new ArrayList<>());

	private final TestClassProvider classProvider = new TestClassProvider();
	private final TestBytecodeProvider bytecodeProvider = new TestBytecodeProvider();
	private final TestTransformerProvider transformerProvider = new TestTransformerProvider();
	private final TestClassTracker classTracker = new TestClassTracker();
	private final TestContainerHandle primaryContainer = new TestContainerHandle();

	@Override
	public String getName() {
		return "mxat-test";
	}

	/**
	 * Honest answer: valid only when the carrier actually gave this service something to serve. A service that
	 * claimed validity without a readable resource root would make every downstream failure look like a Mixin bug.
	 */
	@Override
	public boolean isValid() {
		Path root = resources();
		return root != null && Files.isDirectory(root) && Files.isReadable(root);
	}

	@Override
	public IClassProvider getClassProvider() {
		return classProvider;
	}

	@Override
	public IClassBytecodeProvider getBytecodeProvider() {
		return bytecodeProvider;
	}

	@Override
	public ITransformerProvider getTransformerProvider() {
		return transformerProvider;
	}

	@Override
	public IClassTracker getClassTracker() {
		return classTracker;
	}

	@Override
	public IMixinAuditTrail getAuditTrail() {
		return null;
	}

	@Override
	public Collection<String> getPlatformAgents() {
		return Collections.emptyList();
	}

	/**
	 * Mixin's default logger adapter drops every message, which turns a refused config into silence. The carrier can
	 * ask for a console adapter with {@code -Dmxat.mixinConsoleLog=true}; it is off by default so a normal run stays
	 * quiet.
	 */
	@Override
	protected org.spongepowered.asm.logging.ILogger createLogger(String name) {
		if (Boolean.getBoolean("mxat.mixinConsoleLog")) {
			return new org.spongepowered.asm.logging.LoggerAdapterConsole(name);
		}
		return super.createLogger(name);
	}

	@Override
	public IContainerHandle getPrimaryContainer() {
		return primaryContainer;
	}

	@Override
	public InputStream getResourceAsStream(String name) {
		if (name == null) return null;
		Path root = resources();
		if (root != null) {
			Path candidate = root.resolve(name);
			if (Files.isRegularFile(candidate)) {
				try {
					return Files.newInputStream(candidate);
				} catch (IOException e) {
					return null;
				}
			}
		}
		return TestMixinService.class.getClassLoader().getResourceAsStream(name);
	}

	static Path resources() {
		String dir = System.getProperty("mxat.resources");
		return dir == null ? null : Paths.get(dir).toAbsolutePath();
	}

	/** Class provider: classes come from this service's loader (the carrier's own classpath). */
	static final class TestClassProvider implements IClassProvider {

		@Override
		public URL[] getClassPath() {
			String extra = System.getProperty("mxat.classpath");
			List<URL> urls = new ArrayList<>();
			if (extra != null) {
				for (String part : extra.split(java.io.File.pathSeparator)) {
					if (part.isEmpty()) continue;
					try {
						urls.add(Paths.get(part).toUri().toURL());
					} catch (IOException ignored) {
						// a broken entry must not kill the provider; findClass will report the miss
					}
				}
			}
			return urls.toArray(new URL[0]);
		}

		@Override
		public Class<?> findClass(String name) throws ClassNotFoundException {
			return Class.forName(name, false, TestMixinService.class.getClassLoader());
		}

		@Override
		public Class<?> findClass(String name, boolean initialize) throws ClassNotFoundException {
			Class<?> cls = Class.forName(name, initialize, TestMixinService.class.getClassLoader());
			LOADED.add(name);
			return cls;
		}

		@Override
		public Class<?> findAgentClass(String name, boolean initialize) throws ClassNotFoundException {
			return findClass(name, initialize);
		}
	}

	/** Bytecode provider: reads the class file the carrier laid down for this row, then falls back to the classpath. */
	static final class TestBytecodeProvider implements IClassBytecodeProvider {

		@Override
		public ClassNode getClassNode(String name) throws ClassNotFoundException, IOException {
			return getClassNode(name, false);
		}

		@Override
		public ClassNode getClassNode(String name, boolean runTransformers) throws ClassNotFoundException, IOException {
			byte[] bytes = read(name);
			if (bytes == null) throw new ClassNotFoundException(name);
			ClassNode node = new ClassNode();
			new ClassReader(bytes).accept(node, 0);
			return node;
		}

		private byte[] read(String name) throws IOException {
			String internal = name.replace('.', '/') + ".class";
			Path root = resources();
			if (root != null) {
				Path candidate = root.resolve(internal);
				if (Files.isRegularFile(candidate)) return Files.readAllBytes(candidate);
			}
			try (InputStream in = TestMixinService.class.getClassLoader().getResourceAsStream(internal)) {
				return in == null ? null : in.readAllBytes();
			}
		}
	}

	/**
	 * Transformer provider: legacy transformers only. The engine's own {@code MixinTransformer} is not registered
	 * here - the carrier installs it through {@code MixinEnvironment.setActiveTransformer}, which is the same public
	 * call a launch platform makes.
	 */
	static final class TestTransformerProvider implements ITransformerProvider {

		private final Set<String> exclusions = new LinkedHashSet<>();

		@Override
		public Collection<ITransformer> getTransformers() {
			return Collections.emptyList();
		}

		@Override
		public Collection<ITransformer> getDelegatedTransformers() {
			return Collections.emptyList();
		}

		@Override
		public void addTransformerExclusion(String name) {
			exclusions.add(name);
		}
	}

	/** Class tracker: "loaded" is answered from this service's own loader, not guessed. */
	static final class TestClassTracker implements IClassTracker {

		@Override
		public void registerInvalidClass(String className) {
			// nothing to invalidate here: the carrier never loads a partially woven class
		}

		@Override
		public boolean isClassLoaded(String className) {
			return LOADED.contains(className);
		}

		@Override
		public String getClassRestrictions(String className) {
			return "";
		}
	}
}
