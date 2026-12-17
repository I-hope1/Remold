package remold.ref.migration;

import remold.offset.LayoutPredictor;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pre-flight cross-ClassLoader duplicate-name conflict gate and SystemDictionary integrity detector.
 *
 * <p>On affected JBR 21/25 DCEVM runtimes, {@code Dictionary::update_klass} lacks a runtime guard
 * verifying {@code entry->instance_klass() == old_klass} and iterates all {@code ClassLoaderData}
 * dictionaries by class name. Consequently, structurally redefining a class (or any superclass whose
 * loaded subclasses participate in DCEVM hierarchy updates) when another defining {@link ClassLoader}
 * already holds a class with the exact same binary name silently poisons the other loader's
 * {@code Dictionary}.</p>
 *
 * <p>This gate blocks structural redefinition <b>before</b> Stage A touches {@code redefineClasses}
 * whenever {@code targetClass} or any of its loaded subclasses has a same-named peer in another
 * defining {@link ClassLoader}. Separately, {@link #detectDictionaryPoisoning(Class)} checks whether
 * the JVM's {@code Dictionary} has already been poisoned for {@code targetClass} or its superclass chain.</p>
 */
public final class CrossLoaderConflictGate {

	public static final class Conflict {
		private final String affectedClassName;
		private final boolean viaSubclass;
		private final String affectedLoaderDesc;
		private final String conflictingLoaderDesc;

		Conflict(String affectedClassName, boolean viaSubclass,
		         String affectedLoaderDesc, String conflictingLoaderDesc) {
			this.affectedClassName = affectedClassName;
			this.viaSubclass = viaSubclass;
			this.affectedLoaderDesc = affectedLoaderDesc;
			this.conflictingLoaderDesc = conflictingLoaderDesc;
		}

		public String affectedClassName() { return affectedClassName; }
		public boolean viaSubclass() { return viaSubclass; }
		public String affectedLoaderDesc() { return affectedLoaderDesc; }
		public String conflictingLoaderDesc() { return conflictingLoaderDesc; }

		public String describe() {
			return "Cross-ClassLoader duplicate class name conflict on "
				+ (viaSubclass ? "affected subclass " : "target class ")
				+ affectedClassName
				+ " (defining loader=" + affectedLoaderDesc
				+ ", conflicting loader=" + conflictingLoaderDesc
				+ "); structural redefine rejected pre-flight to prevent JBR Dictionary::update_klass poisoning";
		}
	}

	private CrossLoaderConflictGate() { }

	/** Opt-out property allowing explicit JBR-10785 reproduction under -XX:+UseCompactObjectHeaders. */
	public static final String ALLOW_COMPACT_HEADERS_PROP = "remold.migration.allow_compact_object_headers";

	/**
	 * Checks whether the current JVM was started with {@code -XX:+UseCompactObjectHeaders}
	 * (Project Lilliput), which is empirically affected by JBR-10785 on JBR 25 enhanced redefinition
	 * (leaving stale old-version Klass pointers in object headers after Stage C).
	 *
	 * @return diagnostic message if blocked, or {@code null} if safe/opted out.
	 */
	public static String detectCompactObjectHeadersRisk() {
		if (Boolean.getBoolean(ALLOW_COMPACT_HEADERS_PROP)) {
			return null;
		}
		try {
			List<String> vmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
			return detectCompactObjectHeadersRisk(vmArgs);
		} catch (Throwable ignored) {
			return null;
		}
	}

	/** Package/test-visible overload for deterministic unit testing of JVM input argument detection. */
	public static String detectCompactObjectHeadersRisk(List<String> vmArgs) {
		if (vmArgs == null) return null;
		boolean enabled = false;
		for (String arg : vmArgs) {
			if ("-XX:+UseCompactObjectHeaders".equals(arg)) {
				enabled = true;
			} else if ("-XX:-UseCompactObjectHeaders".equals(arg)) {
				enabled = false;
			}
		}
		if (!enabled) return null;
		return "JVM started with -XX:+UseCompactObjectHeaders; structural Custom Migration is rejected pre-flight "
			+ "due to JBR-10785 (stale old-version object header Klass* after enhanced redefinition). "
			+ "Remove -XX:+UseCompactObjectHeaders or override with -D" + ALLOW_COMPACT_HEADERS_PROP + "=true";
	}

	/**
	 * Checks whether {@code targetClass} or any loaded subclass of {@code targetClass} shares its
	 * exact binary name with another class defined by a different {@link ClassLoader}.
	 *
	 * @return the first detected {@link Conflict}, or {@code null} if no cross-loader name collision exists.
	 */
	public static Conflict findConflict(Class<?> targetClass, Class<?>[] allLoadedClasses) {
		Objects.requireNonNull(targetClass, "targetClass");
		if (allLoadedClasses == null || allLoadedClasses.length == 0) {
			return null;
		}

		// Index all loaded non-array, non-primitive classes by binary name.
		Map<String, List<Class<?>>> byName = new HashMap<>();
		List<Class<?>> affectedClosure = new ArrayList<>();
		affectedClosure.add(targetClass);

		for (Class<?> c : allLoadedClasses) {
			if (c == null || c.isArray() || c.isPrimitive()) continue;
			// Skip Remold's own throwaway offset-prediction loader (never initialized, never redefined,
			// zero live instances; ignored consistently by ClassCopySelector and LoadedClassIndex).
			if (LayoutPredictor.isEphemeralLoader(c.getClassLoader())) continue;
			byName.computeIfAbsent(c.getName(), k -> new ArrayList<>(2)).add(c);
			if (c != targetClass && !c.isInterface() && targetClass.isAssignableFrom(c)) {
				affectedClosure.add(c);
			}
		}

		for (Class<?> aff : affectedClosure) {
			List<Class<?>> peers = byName.get(aff.getName());
			if (peers == null || peers.size() <= 1) continue;
			ClassLoader affLoader = aff.getClassLoader();
			for (Class<?> peer : peers) {
				if (peer == aff) continue;
				if (peer.getClassLoader() != affLoader) {
					return new Conflict(
						aff.getName(),
						aff != targetClass,
						describeLoader(affLoader),
						describeLoader(peer.getClassLoader())
					);
				}
			}
		}
		return null;
	}

	/**
	 * Probes whether the JVM's {@code SystemDictionary} for {@code targetClass}'s loader has already
	 * been poisoned (for {@code targetClass} itself or any non-Object superclass in its hierarchy).
	 *
	 * @return diagnostic message if poisoning is detected, or {@code null} if consistent.
	 */
	public static String detectDictionaryPoisoning(Class<?> targetClass) {
		Objects.requireNonNull(targetClass, "targetClass");
		ClassLoader targetLoader = targetClass.getClassLoader();
		if (targetLoader == null) {
			return null;
		}
		Class<?> cur = targetClass;
		while (cur != null && cur != Object.class) {
			try {
				Class<?> resolved = Class.forName(cur.getName(), false, targetLoader);
				if (resolved != cur) {
					return "JVM SystemDictionary poisoning detected for loader=" + describeLoader(targetLoader)
						+ " resolving " + cur.getName()
						+ ": expected defining loader=" + describeLoader(cur.getClassLoader())
						+ " but Class.forName returned loader=" + describeLoader(resolved.getClassLoader());
				}
			} catch (ClassNotFoundException ignored) {
				// Non-standard loader that hides parent or class not registered in initiating dictionary;
				// do not false-positive as poisoning unless resolution returned a conflicting Class<?>.
			} catch (LinkageError le) {
				return "JVM SystemDictionary linkage anomaly for loader=" + describeLoader(targetLoader)
					+ " resolving " + cur.getName() + ": " + le;
			}
			cur = cur.getSuperclass();
		}
		return null;
	}

	private static String describeLoader(ClassLoader loader) {
		if (loader == null) return "<bootstrap>";
		return loader.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(loader));
	}
}
