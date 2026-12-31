package remold.migration;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Weak-keyed programmatic registry for Custom Migration bindings (Invariant 2).
 *
 * <p>Keyed by {@code WeakHashMap<ClassLoader, Map<String, List<RegisteredMigration>>>} and binary
 * class name string ({@code fqcn}). Never retains a strong reference to {@code Class<?>} or
 * {@code ClassLoader}; unloading a loader automatically reclaims its entries.</p>
 */
public final class RemoldMigrations {

	/** Sentinel key representing the bootstrap {@code null} ClassLoader. */
	private static final ClassLoader BOOTSTRAP_SENTINEL = new ClassLoader(null) { };

	private static final Object LOCK = new Object();
	private static final WeakHashMap<ClassLoader, Map<String, List<RegisteredMigration>>> REGISTRY =
		new WeakHashMap<ClassLoader, Map<String, List<RegisteredMigration>>>();

	private RemoldMigrations() { }

	public static final class RegisteredMigration {
		private final String className;
		private final MigrationKey key;
		private final MigrationFunction function;
		private final MigrationConfig config;
		private final AtomicBoolean active = new AtomicBoolean(true);

		private RegisteredMigration(String className, MigrationKey key,
		                            MigrationFunction function, MigrationConfig config) {
			this.className = className;
			this.key = key;
			this.function = function;
			this.config = config;
		}

		public String className() { return className; }
		public MigrationKey key() { return key; }
		public MigrationFunction function() { return function; }
		public MigrationConfig config() { return config; }
	}

	public static MigrationHandle register(
		ClassLoader loader,
		String className,
		MigrationKey key,
		MigrationFunction function
	) {
		return register(loader, className, key, function, MigrationConfig.defaults());
	}

	public static MigrationHandle register(
		ClassLoader loader,
		String className,
		MigrationKey key,
		MigrationFunction function,
		MigrationConfig config
	) {
		if (className == null || className.isEmpty() || className.indexOf('/') >= 0) {
			throw new IllegalArgumentException("className must be a non-empty binary name (use '.' not '/')");
		}
		if (key == null) {
			throw new IllegalArgumentException("key must not be null");
		}
		if (function == null) {
			throw new IllegalArgumentException("function must not be null");
		}
		MigrationConfig effectiveConfig = config == null ? MigrationConfig.defaults() : config;
		final String normalizedName = className;
		ClassLoader mapKey = loader == null ? BOOTSTRAP_SENTINEL : loader;
		final RegisteredMigration entry = new RegisteredMigration(normalizedName, key, function, effectiveConfig);
		synchronized (LOCK) {
			Map<String, List<RegisteredMigration>> byClass = REGISTRY.get(mapKey);
			if (byClass == null) {
				byClass = new HashMap<String, List<RegisteredMigration>>();
				REGISTRY.put(mapKey, byClass);
			}
			List<RegisteredMigration> list = byClass.get(normalizedName);
			if (list == null) {
				list = new ArrayList<RegisteredMigration>(2);
				byClass.put(normalizedName, list);
			}
			list.add(entry);
		}
		final WeakReference<ClassLoader> weakKey = new WeakReference<ClassLoader>(mapKey);
		return new MigrationHandle() {
			@Override
			public boolean isActive() {
				return entry.active.get() && weakKey.get() != null;
			}

			@Override
			public void close() {
				if (!entry.active.compareAndSet(true, false)) return;
				ClassLoader k = weakKey.get();
				if (k == null) return;
				synchronized (LOCK) {
					Map<String, List<RegisteredMigration>> byClass = REGISTRY.get(k);
					if (byClass == null) return;
					List<RegisteredMigration> list = byClass.get(normalizedName);
					if (list == null) return;
					list.remove(entry);
					if (list.isEmpty()) byClass.remove(normalizedName);
					if (byClass.isEmpty()) REGISTRY.remove(k);
				}
			}
		};
	}

	/** Returns an immutable snapshot of all programmatic bindings registered for (loader, className). */
	public static List<RegisteredMigration> lookup(ClassLoader loader, String className) {
		if (className == null || className.isEmpty()) {
			return Collections.emptyList();
		}
		ClassLoader mapKey = loader == null ? BOOTSTRAP_SENTINEL : loader;
		synchronized (LOCK) {
			Map<String, List<RegisteredMigration>> byClass = REGISTRY.get(mapKey);
			if (byClass == null) return Collections.emptyList();
			List<RegisteredMigration> list = byClass.get(className);
			if (list == null || list.isEmpty()) return Collections.emptyList();
			return Collections.unmodifiableList(new ArrayList<RegisteredMigration>(list));
		}
	}

	/** Diagnostic helper for tests to verify weak-key reclamation. */
	public static int registeredLoaderCount() {
		synchronized (LOCK) {
			return REGISTRY.size();
		}
	}

	public static void clearForLoader(ClassLoader loader) {
		ClassLoader mapKey = loader == null ? BOOTSTRAP_SENTINEL : loader;
		synchronized (LOCK) {
			Map<String, List<RegisteredMigration>> removed = REGISTRY.remove(mapKey);
			if (removed != null) {
				for (List<RegisteredMigration> list : removed.values()) {
					if (list == null) continue;
					for (RegisteredMigration entry : list) {
						entry.active.set(false);
					}
				}
			}
		}
	}
}
