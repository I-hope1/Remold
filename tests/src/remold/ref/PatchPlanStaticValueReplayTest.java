package remold.ref;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A static {@link InitFix.ValueReplayTask} is a write that needs the stage-C deopt barrier even when
 * there are no live instances to enumerate. {@link InitFix.PatchPlan#hasStatic()} must therefore
 * include static value-replay tasks, otherwise {@link InitFix#requiresTwoPhase} skips stage A/C for
 * a class whose only patch is a static value replay plus an added instance field.
 */
class PatchPlanStaticValueReplayTest {

	private static InitFix.ValueReplayTask replayTask(boolean isStatic) {
		return new InitFix.ValueReplayTask("v", isStatic, "Lkx/Vec;",
			"old-fp", "new-fp", "ctor-fp", "equals-fp", "buildOld$v", "buildNew$v");
	}

	private static InitFix.FieldPatchTask instanceTask() {
		return new InitFix.FieldPatchTask("patch$added", "added", false, Set.of());
	}

	@Test
	void staticValueReplayTaskMakesHasStaticTrue() {
		InitFix.PatchPlan plan = new InitFix.PatchPlan(
			List.of(instanceTask()), List.of(), Map.of(), Map.of(), List.of(),
			List.of(replayTask(true)));

		assertTrue(plan.hasStatic(),
			"a static value-replay task must count as a static write");
	}

	@Test
	void requiresTwoPhaseIsTrueEvenWhenTheLiveProbeSaysNoInstances() {
		Class<?> host = PatchPlanStaticValueReplayTest.class;
		InitFix.PatchPlan plan = new InitFix.PatchPlan(
			List.of(instanceTask()), List.of(), Map.of(), Map.of(), List.of(),
			List.of(replayTask(true)));
		InitFix.PENDING.put(host,
			new InitFix.PendingPatch(plan, null, System.nanoTime(), true, Map.of()));
		try {
			assertTrue(InitFix.requiresTwoPhase(host, () -> false),
				"the static value-replay write still needs the stage-C deopt barrier");
		} finally {
			InitFix.PENDING.remove(host);
		}
	}

	@Test
	void instanceOnlyValueReplayStillUsesTheLiveInstanceProbe() {
		Class<?> host = PatchPlanStaticValueReplayTest.class;
		InitFix.PatchPlan plan = new InitFix.PatchPlan(
			List.of(instanceTask()), List.of(), Map.of(), Map.of(), List.of(),
			List.of(replayTask(false)));
		InitFix.PENDING.put(host,
			new InitFix.PendingPatch(plan, null, System.nanoTime(), true, Map.of()));
		try {
			assertFalse(plan.hasStatic());
			assertFalse(InitFix.requiresTwoPhase(host, () -> false),
				"without static tasks and without live instances stage A is not needed");
			assertTrue(InitFix.requiresTwoPhase(host, () -> true));
		} finally {
			InitFix.PENDING.remove(host);
		}
	}
}
