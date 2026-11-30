package remold;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Test-only arming for {@link TwoPhaseCoordinator#STAGE_C_OPERATION}.
 *
 * <p><b>This class is not part of the shipped agent.</b> It lives in the {@code testseam} source set, which is
 * compiled into {@code remold-agent-testseam.jar} only; {@code verifyReleaseAgentHasNoTestSeam} fails the build
 * if any of it leaks into {@code remold-agent.jar}. It sits in package {@code remold} on purpose: that is what
 * lets it assign the package-private slot without exposing any public API, and it works because the test child
 * runs the agent jar on the system class path, so this class and {@code TwoPhaseCoordinator} share one runtime
 * package. A probe loaded by the same system loader reaches it with {@code Class.forName("remold.StageCSeam")}.</p>
 *
 * <p>Arming sources (all read here, never in production code):</p>
 * <ul>
 *   <li>{@code -Dremold.test.stageCInjectedFailure=<fqcn>} - duck-typed {@code redefine(ClassDefinition[])}
 *       implementation that throws when the seam fails a call;</li>
 *   <li>{@code -Dremold.test.stageCInjectedCalls=N} - fail the next N redefine calls (a two-phase round with one
 *       class issues bulk + one per-class retry, so N=2 fails exactly one round);</li>
 *   <li>{@code -Dremold.test.stageCInjectionArmFile=<path>} - fail every call while that file exists, so the probe
 *       decides when a failure starts and stops instead of guessing a call count.</li>
 * </ul>
 */
public final class StageCSeam {

	private static final AtomicInteger CALLS_LEFT = new AtomicInteger();
	private static final List<String> EVENTS = new ArrayList<>();
	private static volatile BooleanSupplier extraGate;
	private static volatile String armedMode = "disarmed";

	private StageCSeam() {
	}

	/**
	 * Arms the seam from the system properties above. Idempotent; call once per child JVM before the round that
	 * must fail. Returns a human-readable status line for the probe's evidence.
	 */
	public static String arm() {
		String cls = System.getProperty("remold.test.stageCInjectedFailure");
		String armFile = System.getProperty("remold.test.stageCInjectionArmFile");
		if (cls == null || cls.isBlank()) {
			armedMode = "disarmed";
			TwoPhaseCoordinator.STAGE_C_OPERATION = null;
			return "disarmed:no-injection-class";
		}
		Method redefine = null;
		Object target = null;
		try {
			Class<?> armed = Class.forName(cls, true, loaderFor(cls));
			target = armed.getDeclaredConstructor().newInstance();
			redefine = armed.getMethod("redefine", ClassDefinition[].class);
		} catch (Throwable t) {
			armedMode = "disarmed";
			TwoPhaseCoordinator.STAGE_C_OPERATION = null;
			return "disarmed:cannot-load:" + cls + ":" + t;
		}
		int calls = parseCalls(System.getProperty("remold.test.stageCInjectedCalls", "0"));
		CALLS_LEFT.set(calls);
		final Object op = target;
		final Method m = redefine;
		final String file = armFile;
		TwoPhaseCoordinator.STAGE_C_OPERATION = defs -> {
			boolean armed = (file != null && Files.exists(Paths.get(file))) || CALLS_LEFT.getAndDecrement() > 0;
			if (file == null || !Files.exists(Paths.get(file))) {
				// getAndDecrement above already consumed one credit; give it back when the file drives arming.
				if (file != null) CALLS_LEFT.incrementAndGet();
			}
			BooleanSupplier gate = extraGate;
			boolean gated = gate == null || gate.getAsBoolean();
			if (!armed || !gated) return false;
			record("injected:" + (defs == null ? 0 : defs.length) + " class(es)");
			try {
				Object handled = m.invoke(op, (Object) defs);
				return Boolean.TRUE.equals(handled);
			} catch (InvocationTargetException ite) {
				Throwable cause = ite.getCause();
				if (cause instanceof Exception e) throw e;
				if (cause instanceof Error e) throw e;
				throw ite;
			}
		};
		armedMode = "armed:" + cls + (file != null ? ":file=" + file : ":calls=" + calls);
		return armedMode;
	}

	/** Disarms the seam: stage C goes back to the real {@code Instrumentation.redefineClasses}. */
	public static void disarm() {
		TwoPhaseCoordinator.STAGE_C_OPERATION = null;
		CALLS_LEFT.set(0);
		armedMode = "disarmed";
	}

	/** Current arming state, for evidence lines. */
	public static String status() {
		return armedMode + ":callsLeft=" + CALLS_LEFT.get();
	}

	/** Notes recorded by the seam itself, oldest first. */
	public static List<String> events() {
		synchronized (EVENTS) {
			return new ArrayList<>(EVENTS);
		}
	}

	/**
	 * Wraps the live {@link Instrumentation} with a recorder so a scenario can prove that a <b>real</b>
	 * {@code redefineClasses} call happened and see what the JVM threw. Calls are forwarded unchanged, so the
	 * agent's behaviour is untouched; this is test-only instrumentation bookkeeping.
	 */
	public static void installRedefineRecorder() {
		Instrumentation current = RemoldAgent.getInstrumentation();
		if (current == null) return;
		Recorder handler = new Recorder(current);
		Instrumentation proxy = (Instrumentation) Proxy.newProxyInstance(
			StageCSeam.class.getClassLoader(), new Class<?>[] {Instrumentation.class}, handler);
		RemoldAgent.swapInstrumentationForTest(proxy);
	}

	/**
	 * Whether the product blacklisted a class after catching a JVM-level throwable ({@code InternalError} /
	 * {@code VerifyError}) from a real redefinition. Only that code path can set it, so it is evidence that the JVM
	 * itself refused the bytes - not a proxy for "the round looked fine".
	 */
	public static boolean vmPoisoned(String dotClassName) {
		return RemoldAgent.isVmRedefinitionPoisoned(dotClassName);
	}

	/** Whether the most recent redefinition ended in a JVM-level failure. */
	public static boolean lastVmLevelFailure() {
		return RemoldAgent.lastRedefineFailedAtVmLevel();
	}

	/** Number of {@code redefineClasses} calls the JVM actually received since the recorder was installed. */
	public static int realRedefineCalls() {
		return Recorder.CALLS.get();
	}

	/** Every throwable the JVM raised from {@code redefineClasses}, oldest first. */
	public static List<String> realRedefineFailures() {
		return Recorder.failures();
	}

	/** Last throwable the JVM raised from {@code redefineClasses}, or {@code null}. */
	public static String lastRedefineFailure() {
		return Recorder.LAST_FAILURE;
	}

	/** Clears the recorder counters. */
	public static void resetRecorder() {
		Recorder.CALLS.set(0);
		Recorder.LAST_FAILURE = null;
		Recorder.FAILURES.clear();
	}

	private static void record(String event) {
		synchronized (EVENTS) {
			EVENTS.add(event);
			if (EVENTS.size() > 64) EVENTS.remove(0);
		}
	}

	private static int parseCalls(String raw) {
		try {
			return Math.max(0, Integer.parseInt(raw.trim()));
		} catch (Exception e) {
			return 0;
		}
	}

	/** TCCL first (the probe), then the system loader, then this class's loader. */
	private static ClassLoader loaderFor(String className) {
		for (ClassLoader cl : new ClassLoader[] {Thread.currentThread().getContextClassLoader(),
		                                          ClassLoader.getSystemClassLoader(),
		                                          StageCSeam.class.getClassLoader()}) {
			if (cl == null) continue;
			try {
				Class.forName(className, false, cl);
				return cl;
			} catch (Throwable ignored) {
				// try the next loader
			}
		}
		return StageCSeam.class.getClassLoader();
	}

	/** Type, message and the full cause chain - the JVM often wraps its real reason one level down. */
	static String describe(Throwable t) {
		StringBuilder sb = new StringBuilder();
		for (Throwable c = t; c != null; c = c.getCause()) {
			if (sb.length() > 0) sb.append(" <- ");
			sb.append(c.getClass().getName()).append(": ").append(c.getMessage());
			if (c.getCause() == c) break;
		}
		return sb.toString();
	}

	/** Forwards every call; records {@code redefineClasses} invocations and their failures. */
	static final class Recorder implements java.lang.reflect.InvocationHandler {
		static final AtomicInteger CALLS = new AtomicInteger();
		static final List<String> FAILURES = new java.util.concurrent.CopyOnWriteArrayList<>();
		static volatile String LAST_FAILURE;

		static List<String> failures() {
			return new ArrayList<>(FAILURES);
		}

		private final Instrumentation delegate;

		Recorder(Instrumentation delegate) {
			this.delegate = delegate;
		}

		@Override
		public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
			if ("redefineClasses".equals(method.getName())) {
				CALLS.incrementAndGet();
				try {
					return method.invoke(this.delegate, args);
				} catch (InvocationTargetException ite) {
					Throwable cause = ite.getCause();
					LAST_FAILURE = describe(cause);
					FAILURES.add(LAST_FAILURE);
					throw cause;
				}
			}
			try {
				return method.invoke(this.delegate, args);
			} catch (InvocationTargetException ite) {
				throw ite.getCause();
			}
		}
	}

	/** Absolute path helper used by tests that need to build an arm-file path next to their logs. */
	public static String resolveAgainstTmp(String name) {
		return new File(System.getProperty("java.io.tmpdir"), name).getAbsolutePath();
	}
}
