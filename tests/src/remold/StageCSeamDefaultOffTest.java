package remold;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The stage C redefine seam must be <b>inert in production</b>: a {@code null} slot, no arming code, and no
 * system property that can change the redefine path.
 *
 * <p>It is not enough that the slot starts null. The previous version of this seam resolved itself from
 * {@code -Dremold.test.stageCInjectedFailure} inside {@code TwoPhaseCoordinator}, so any plugin could call
 * {@code System.setProperty(...)} and make the agent skip the real {@code Instrumentation.redefineClasses} while
 * it kept advancing caches and the changeset ledger. The guards below are therefore structural: the production
 * class must not contain the resolution machinery at all, and setting the property must be provably inert.</p>
 *
 * <p>The arming code lives in the {@code testseam} source set ({@code remold.StageCSeam}) which is compiled into
 * {@code remold-agent-testseam.jar} only; {@code :core:verifyReleaseAgentHasNoTestSeam} proves the release jar
 * does not contain it.</p>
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
		TwoPhaseCoordinator.STAGE_C_OPERATION = null;
	}

	@AfterEach
	void cleanUp() {
		TwoPhaseCoordinator.STAGE_C_OPERATION = this.originalState;
		RemoldAgent.swapInstrumentationForTest(this.originalInstrumentation);
		RemoldAgent.logger = this.originalLogger;
	}

	/** The slot exists, is package-private (not reachable from another package) and starts null. */
	@Test
	void slotIsPackagePrivateAndNull() throws Exception {
		Field slot = TwoPhaseCoordinator.class.getDeclaredField("STAGE_C_OPERATION");
		assertEquals(0, Modifier.PUBLIC & slot.getModifiers(),
			"the seam slot must not be public API - external code must have no handle on it");
		assertEquals(0, Modifier.PROTECTED & slot.getModifiers(),
			"the seam slot must not be protected either");
		assertNull(TwoPhaseCoordinator.STAGE_C_OPERATION, "the seam slot must start null");
	}

	/**
	 * The requirement behind the review finding: a deployment cannot arm the seam through a system property.
	 * Setting the old arming property and driving a redefine round must still reach the real
	 * {@code Instrumentation.redefineClasses}.
	 */
	@Test
	void systemPropertyCannotArmTheSeam() throws Exception {
		System.setProperty("remold.test.stageCInjectedFailure", "does.not.Exist");
		try {
			TwoPhaseCoordinator.applyRedefinitions(List.of(new ClassDefinition(MinimalFixture.class,
				MinimalFixture.bytes())), List.of(), new RemoldAgent.RoundSkips());
			assertNull(TwoPhaseCoordinator.STAGE_C_OPERATION,
				"no production code path may install a redefine operation from a system property");
			assertEquals(1, this.instrumentation.redefinitions.size(),
				"the real redefineClasses call must still happen while the property is set");
		} finally {
			System.clearProperty("remold.test.stageCInjectedFailure");
		}
	}

	/** With the slot unarmed, a two-phase round must reach the real redefine as well. */
	@Test
	void unarmedSeamStillCallsTheRealRedefineForStageC() throws Exception {
		TwoPhaseCoordinator.applyRedefinitions(List.of(new ClassDefinition(MinimalFixture.class,
			MinimalFixture.bytes())), List.of("x.Y"), List.of(), new RemoldAgent.RoundSkips(), null);
		assertEquals(1, this.instrumentation.redefinitions.size(),
			"a null operation must be the only production path: one real redefineClasses call");
		assertSame(MinimalFixture.class,
			this.instrumentation.redefinitions.get(0)[0].getDefinitionClass(),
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
