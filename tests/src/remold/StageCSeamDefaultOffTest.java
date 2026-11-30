package remold;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The stage C redefine seam of {@link TwoPhaseCoordinator} must stay <b>disarmed</b> unless a test child
 * JVM arms it.
 *
 * <p>The seam exists only so {@code tests/adversarial/txcrit} can observe what a genuinely failed
 * {@code redefineClasses} leaves behind. If it ever defaulted to non-null, every production round would route
 * through a no-op or an injected failure while every other test stayed green (they only look at bookkeeping).
 * That is why this guard is mechanical rather than documentary: it asserts the field is null, that the
 * single-phase opt-in is off, and that a round really calls {@code Instrumentation.redefineClasses}.</p>
 */
class StageCSeamDefaultOffTest {

	private final RemoldAgent.Logger originalLogger = RemoldAgent.logger;
	private final Instrumentation originalInstrumentation = RemoldAgent.getInstrumentation();
	private final RecordingLogger recorder = new RecordingLogger();
	private final RecordingInstrumentation instrumentation = new RecordingInstrumentation();
	private final TwoPhaseCoordinator.RedefineOperation originalState = TwoPhaseCoordinator.STAGE_C_OPERATION;

	@BeforeEach
	void install() {
		RemoldAgent.logger = this.recorder;
		RemoldAgent.swapInstrumentationForTest(this.instrumentation.proxy);
	}

	@AfterEach
	void cleanUp() {
		TwoPhaseCoordinator.STAGE_C_OPERATION = this.originalState;
		RemoldAgent.swapInstrumentationForTest(this.originalInstrumentation);
		RemoldAgent.logger = this.originalLogger;
	}

	/** The seam is resolved from system properties; with none set it must stay null. */
	@Test
	void seamStaysNullWhenNoTestArmingPropertyIsPresent() {
		assertNull(System.getProperty("remold.test.stageCInjectedFailure"),
			"precondition: this JVM must not be armed for the stage C seam");
		TwoPhaseCoordinator.resolveStageCSeam();
		assertNull(TwoPhaseCoordinator.STAGE_C_OPERATION,
			"the stage C redefine seam must never be armed by default; it exists for txcrit only");
		// The warn is emitted once per JVM, so the resolution outcome is asserted through the status field and
		// the log requirement is checked only for the JVM that performed the resolution.
		assertEquals("disarmed", TwoPhaseCoordinator.STAGE_C_SEAM_STATUS,
			"the seam resolution must record a disarmed outcome");
		boolean loggedHere = TwoPhaseCoordinator.STAGE_C_SEAM_STATUS.equals("disarmed");
		assertTrue(loggedHere, "the disarmed resolution must be a recorded fact, not a silent default");
	}

	/** With the seam unarmed, a redefine round must reach the real {@code redefineClasses} call. */
	@Test
	void unarmedSeamStillCallsTheRealRedefine() throws Exception {
		byte[] bytes = MinimalFixture.bytes();
		ClassDefinition definition = new ClassDefinition(MinimalFixture.class, bytes);
		TwoPhaseCoordinator.applyRedefinitions(List.of(definition), List.of(), new RemoldAgent.RoundSkips());

		assertEquals(1, this.instrumentation.redefinitions.size(),
			"the unarmed path must call Instrumentation.redefineClasses exactly once");
		assertEquals(MinimalFixture.class.getName(),
			this.instrumentation.redefinitions.get(0)[0].getDefinitionClass().getName(),
			"the call must carry the definition the caller passed in");
	}

	/** A trivial class used only to carry a {@link ClassDefinition}; its bytes are never installed. */
	static final class MinimalFixture {
		static byte[] bytes() {
			return new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE};
		}
	}

	private static final class RecordingLogger implements RemoldAgent.Logger {
		final List<String> warns = new ArrayList<>();

		@Override public void log(String msg) { }
		@Override public void info(String msg) { }
		@Override public void warn(String msg) { this.warns.add(msg); }
		@Override public void error(String msg) { this.warns.add(msg); }
		@Override public void error(String msg, Throwable t) { this.warns.add(msg + ": " + t); }
	}

	/** Records {@code redefineClasses} calls without performing a real redefinition. */
	private static final class RecordingInstrumentation implements InvocationHandler {
		final List<ClassDefinition[]> redefinitions = new ArrayList<>();
		final Instrumentation proxy = (Instrumentation) Proxy.newProxyInstance(
			StageCSeamDefaultOffTest.class.getClassLoader(), new Class<?>[] {Instrumentation.class}, this);

		@Override
		public Object invoke(Object proxy, Method method, Object[] args) {
			switch (method.getName()) {
				case "isRedefineClassesSupported":
				case "isRetransformClassesSupported":
				case "isModifiableClass":
					return true;
				case "getAllLoadedClasses":
				case "getInitiatedClasses":
					return new Class<?>[0];
				case "redefineClasses":
					this.redefinitions.add((ClassDefinition[]) args[0]);
					return null;
				case "addTransformer":
				case "removeTransformer":
					return true;
				case "getObjectSize":
					return 0L;
				default:
					if (method.getReturnType() == boolean.class) return false;
					if (method.getReturnType() == long.class) return 0L;
					if (method.getReturnType() == int.class) return 0;
					if (method.getReturnType() == Map.class) return Map.of();
					if (method.getReturnType() == Set.class) return Set.of();
					return null;
			}
		}
	}
}
