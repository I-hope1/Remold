package remold.vcs;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Revert planning and forward-revert commits
 * ({@code docs/vcs/01-bytecode-changeset-vcs.md} §2.1.1 interval revert constraints).
 *
 * <p><b>What is guarded</b>: the target byte set for a revert is the union of classes changed in
 * {@code (target, HEAD]}, each resolved to its latest Eff at {@code seq <= target} or to its
 * {@code Eff_0} baseline; a missing byte refuses the whole revert; and the never-roll-back rule
 * appends a new generation instead of rewriting history.</p>
 */
class ChangesetRevertTest {

	private static final long SCOPE = 11L;

	@AfterEach
	void cleanUp() {
		System.clearProperty("remold.vcs.eff_bytes");
		System.clearProperty("remold.vcs.changeset_window");
		ChangesetLog.INSTANCE.reset();
	}

	private static byte[] bytes(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	private static Map<String, Changeset.Entry> entry(String className, byte[] raw, byte[] eff) {
		Map<String, Changeset.Entry> map = new LinkedHashMap<>();
		// effHash must be the real content hash: the revert planner resolves bytes by it.
		map.put(className, new Changeset.Entry(className, ChangesetLog.effSha256(raw),
		 ChangesetLog.effSha256(eff), Changeset.metaDigest(className, List.of(), Map.of(), Map.of(), 0)));
		return map;
	}

	private static Changeset commit(ChangesetLog log, String round, String className, byte[] eff) {
		return commit(log, round, className, null, eff);
	}

	private static Changeset commit(ChangesetLog log, String round, String className,
	                                byte[] effBefore, byte[] eff) {
		Map<String, byte[]> before = new LinkedHashMap<>();
		if (effBefore != null) before.put(className, effBefore);
		Map<String, byte[]> now = new LinkedHashMap<>();
		now.put(className, eff);
		return log.commit(SCOPE, round, entry(className, eff, eff), Changeset.Manifest.EMPTY,
		 List.of(), Changeset.currentAlgoVersion(), "", Changeset.PatchTiming.AFTER_COMMIT,
		 before, now);
	}

	/** D1: a class modified twice reverts to the byte set of the earlier generation. */
	@Test
	void revertUsesTheLatestEffAtOrBeforeTheTarget() {
		ChangesetLog log = ChangesetLog.INSTANCE;
		byte[] one = bytes("v1");
		byte[] two = bytes("v2");
		commit(log, "r1", "a/A", one);
		commit(log, "r2", "a/A", two);

		ChangesetLog.RevertPlan plan = log.revertPlan(SCOPE, 1L);

		assertEquals(1L, plan.targetSeq());
		assertEquals(2L, plan.headSeq());
		assertEquals(1, plan.targets().size());
		assertArrayEquals(one, plan.targets().get("a/A").bytes(),
		 "reverting to seq 1 must restore the seq 1 bytes, not the current head bytes");
	}

	/**
	 * D1/D2: a class whose first modification sits inside the reverted range reverts to its Eff_0
	 * baseline. Without the baseline slot the revert would have no bytes for that class at all.
	 */
	@Test
	void revertFallsBackToTheEff0BaselineForFirstTimeClasses() {
		ChangesetLog log = ChangesetLog.INSTANCE;
		byte[] baseline = bytes("pre-hot-reload");
		byte[] firstEdit = bytes("first-edit");

		commit(log, "r1", "a/A", bytes("a1"));
		// B first enters the chain at seq 2: the bytes in effect before that round are its Eff_0.
		commit(log, "r2", "a/B", baseline, firstEdit);

		ChangesetLog.RevertPlan toOne = log.revertPlan(SCOPE, 1L);
		assertArrayEquals(baseline, toOne.targets().get("a/B").bytes(),
		 "B was first modified inside the reverted range, so its target is the Eff_0 baseline");
		assertEquals(1, toOne.targets().size(),
		 "A was last changed at the target generation itself, so it needs no revert");

		Changeset second = log.bySeq(SCOPE, 2L).orElseThrow();
		assertTrue(second.eff0().containsKey("a/B"), "the baseline is recorded on the generation that introduced it");
	}

	/**
	 * D2/D3: when the retained Eff blob is gone the revert is refused as a whole. A partial revert
	 * would leave half the batch on the new generation, which is worse than refusing.
	 */
	@Test
	void missingEffBytesRefuseTheWholeRevert() {
		System.setProperty("remold.vcs.eff_bytes", "0");
		ChangesetLog log = ChangesetLog.INSTANCE;
		commit(log, "r1", "a/A", bytes("v1"));
		commit(log, "r2", "a/A", bytes("v2"));

		ChangesetLog.NotRevertableException refused = assertThrows(ChangesetLog.NotRevertableException.class,
		 () -> log.revertPlan(SCOPE, 1L));
		assertTrue(refused.getMessage().contains("NOT_REVERTABLE"));
		assertEquals(Changeset.Availability.REPLAYABLE, refused.level(),
		 "the generation itself is still addressable/replayable; only the bytes are gone");
	}

	/** D3: a target seq that is not in the window is refused outright. */
	@Test
	void targetOutsideTheWindowIsRefused() {
		ChangesetLog log = ChangesetLog.INSTANCE;
		commit(log, "r1", "a/A", bytes("v1"));
		commit(log, "r2", "a/A", bytes("v2"));

		ChangesetLog.NotRevertableException refused = assertThrows(ChangesetLog.NotRevertableException.class,
		 () -> log.revertPlan(SCOPE, 99L));
		assertEquals(Changeset.Availability.ADDRESSABLE, refused.level(),
		 "an unknown generation is addressable at best");
	}

	/**
	 * D5: the revert lands as a NEW generation. Rewriting seq would create a chain that no longer
	 * describes what happened; appending keeps the export linear and the parent link intact.
	 */
	@Test
	void forwardRevertAppendsANewGenerationInsteadOfRewinding() {
		ChangesetLog log = ChangesetLog.INSTANCE;
		byte[] one = bytes("v1");
		commit(log, "r1", "a/A", one);
		commit(log, "r2", "a/A", bytes("v2"));
		Changeset before = log.head(SCOPE).orElseThrow();

		ChangesetLog.RevertPlan plan = log.revertPlan(SCOPE, 1L);
		Changeset forward = log.appendForwardRevert(SCOPE, plan, "revert", Changeset.currentAlgoVersion(),
		 "", Changeset.PatchTiming.AFTER_COMMIT);

		assertEquals(before.seq() + 1, forward.seq(), "the revert is the next generation, not a rewind");
		assertEquals(before.id(), forward.parentId());
		assertEquals(1L, forward.revertedToSeq());
		assertEquals(3, log.size(SCOPE), "history keeps every generation it had");

		ChangesetLog.RevertPlan back = log.revertPlan(SCOPE, 3L);
		assertTrue(back.isEmpty(), "reverting to the newest generation is a no-op");
	}

	/** D8: identical inputs produce identical plans, so a plan can be compared and logged. */
	@Test
	void plansAreDeterministic() {
		ChangesetLog log = ChangesetLog.INSTANCE;
		commit(log, "r1", "a/A", bytes("v1"));
		commit(log, "r2", "a/B", bytes("pre-b"), bytes("x1"));
		commit(log, "r3", "a/A", bytes("v2"));

		ChangesetLog.RevertPlan first = log.revertPlan(SCOPE, 1L);
		ChangesetLog.RevertPlan second = log.revertPlan(SCOPE, 1L);

		assertEquals(first.targets().keySet(), second.targets().keySet());
		for (String name : first.targets().keySet()) {
			assertArrayEquals(first.targets().get(name).bytes(), second.targets().get(name).bytes());
			assertEquals(first.targets().get(name).effHash(), second.targets().get(name).effHash());
		}
	}

	/** D1: the plan covers every class changed inside the reverted range, not just the head's. */
	@Test
	void planCoversTheWholeRevertedRange() {
		ChangesetLog log = ChangesetLog.INSTANCE;
		commit(log, "r1", "a/A", bytes("a1"));
		commit(log, "r2", "a/A", bytes("a2"));
		commit(log, "r3", "a/B", bytes("pre-b"), bytes("b1"));

		ChangesetLog.RevertPlan plan = log.revertPlan(SCOPE, 1L);

		assertEquals(2, plan.targets().size(), "A changed at seq 2 and B first appeared at seq 3");
		assertTrue(plan.targets().containsKey("a/A"));
		assertTrue(plan.targets().containsKey("a/B"));
		assertNotEquals(plan.targets().get("a/A").effHash(), plan.targets().get("a/B").effHash());
	}

	/**
	 * R03 (default 32-gen window): seq 1 modifies Foo (Eff_0 -> A1), seq 2..32 modify only Z,
	 * and seq 33 modifies Foo -> A2 (evicting seq 1 from the 32-generation window).
	 * Reverting to seq 32 MUST restore A1 (GENERATION), NEVER silently fall back to Eff_0.
	 */
	@Test
	void defaultWindowEvictionRestoresEvictedPriorGenerationNotEff0() {
		assertEquals(32, ChangesetLog.window(), "precondition: default window is 32");
		ChangesetLog log = ChangesetLog.INSTANCE;
		byte[] fooEff0 = bytes("foo-eff0");
		byte[] fooA1 = bytes("foo-A1");
		byte[] fooA2 = bytes("foo-A2");

		commit(log, "r1", "p/Foo", fooEff0, fooA1);
		for (int i = 2; i <= 32; i++) {
			commit(log, "r" + i, "p/Z", i == 2 ? bytes("z-eff0") : null, bytes("z-" + i));
		}
		commit(log, "r33", "p/Foo", fooA2);

		assertEquals(32, log.size(SCOPE), "precondition: window holds 32 generations");
		assertTrue(log.bySeq(SCOPE, 1L).isEmpty(), "precondition: seq 1 was evicted by seq 33");
		assertTrue(log.bySeq(SCOPE, 32L).isPresent(), "precondition: seq 32 is still in window");
		assertEquals(33L, log.head(SCOPE).orElseThrow().seq(), "precondition: head is seq 33");

		ChangesetLog.RevertPlan plan = log.revertPlan(SCOPE, 32L);
		assertEquals(1, plan.targets().size(), "only Foo changed in (32, 33]");
		ChangesetLog.RevertTarget foo = plan.targets().get("p/Foo");
		assertEquals(ChangesetLog.RevertTargetKind.GENERATION, foo.kind(),
		 "Foo was modified at evicted seq 1, so seq 32 must restore GENERATION A1, not EFF0");
		assertArrayEquals(fooA1, foo.bytes(),
		 "reverting to seq 32 must restore A1 bytes, not Eff_0");
		assertEquals(ChangesetLog.effSha256(fooA1), foo.effHash());
	}

	/**
	 * R03 (small window=2 contrast): verifies evicted-frontier restoration AND fail-closed refusal
	 * when targetSeq is older than the evicted window floor or when frontier bytes were dropped.
	 */
	@Test
	void smallWindowEvictedFrontierRestoresPriorGenerationAndFailsClosedWhenUnavailable() {
		System.setProperty("remold.vcs.changeset_window", "2");
		assertEquals(2, ChangesetLog.window(), "precondition: window overridden to 2");

		ChangesetLog log = ChangesetLog.INSTANCE;
		byte[] fooEff0 = bytes("foo-eff0");
		byte[] fooA1 = bytes("foo-A1");
		byte[] fooA2 = bytes("foo-A2");

		commit(log, "r1", "p/Foo", fooEff0, fooA1);
		commit(log, "r2", "p/Z", bytes("z-eff0"), bytes("z-1"));
		commit(log, "r3", "p/Foo", fooA2);

		assertEquals(2, log.size(SCOPE), "precondition: window size is 2");
		assertTrue(log.bySeq(SCOPE, 1L).isEmpty(), "precondition: seq 1 was evicted");

		ChangesetLog.RevertPlan toTwo = log.revertPlan(SCOPE, 2L);
		ChangesetLog.RevertTarget foo = toTwo.targets().get("p/Foo");
		assertEquals(ChangesetLog.RevertTargetKind.GENERATION, foo.kind(),
		 "evicted pre-window modification must resolve as GENERATION, not EFF0");
		assertArrayEquals(fooA1, foo.bytes(), "must restore A1 from evicted frontier");

		// Target older than the window floor (evicted seq 1) must be refused fail-closed.
		ChangesetLog.NotRevertableException evictedTarget = assertThrows(
		 ChangesetLog.NotRevertableException.class,
		 () -> log.revertPlan(SCOPE, 1L));
		assertEquals(Changeset.Availability.ADDRESSABLE, evictedTarget.level());
		assertTrue(evictedTarget.getMessage().contains("NOT_REVERTABLE"));

		// Frontier bytes unavailable (dropped by eff_bytes budget) while Eff_0 IS still retained:
		// MUST refuse fail-closed rather than silently falling back to Eff_0!
		log.reset();
		System.setProperty("remold.vcs.eff_bytes", "64");
		byte[] largeA1 = bytes("A".repeat(128));
		commit(log, "r1", "p/Foo", fooEff0, largeA1);
		commit(log, "r2", "p/Z", bytes("z0"), bytes("z1"));
		commit(log, "r3", "p/Foo", fooA2);

		assertTrue(log.bySeq(SCOPE, 1L).isEmpty(), "precondition: seq 1 was evicted");
		assertTrue(log.effDroppedCount() > 0, "precondition: largeA1 exceeded eff_bytes budget and was dropped");

		ChangesetLog.NotRevertableException missingFrontier = assertThrows(
		 ChangesetLog.NotRevertableException.class,
		 () -> log.revertPlan(SCOPE, 2L),
		 "missing evicted-frontier bytes must refuse fail-closed, never fall back to Eff_0");
		assertEquals(Changeset.Availability.REPLAYABLE, missingFrontier.level());
		assertTrue(missingFrontier.missingClasses().contains("p/Foo"),
		 "refusal must identify p/Foo as missing: " + missingFrontier.missingClasses());
	}

	/**
	 * R03 negative control: a class genuinely modified for the FIRST time at seq 33 (never touched
	 * in seq 1..32, even though seq 1 was evicted) must still cleanly revert to EFF0.
	 */
	@Test
	void firstTimeClassAfterWindowEvictionStillRevertsToEff0() {
		assertEquals(32, ChangesetLog.window(), "precondition: default window is 32");
		ChangesetLog log = ChangesetLog.INSTANCE;
		for (int i = 1; i <= 32; i++) {
			commit(log, "r" + i, "p/Z", i == 1 ? bytes("z-eff0") : null, bytes("z-" + i));
		}
		byte[] freshEff0 = bytes("fresh-eff0");
		byte[] freshV1 = bytes("fresh-v1");
		commit(log, "r33", "p/Fresh", freshEff0, freshV1);

		assertEquals(32, log.size(SCOPE), "precondition: window holds 32 generations");
		assertTrue(log.bySeq(SCOPE, 1L).isEmpty(), "precondition: seq 1 was evicted");

		ChangesetLog.RevertPlan plan = log.revertPlan(SCOPE, 32L);
		assertEquals(1, plan.targets().size());
		ChangesetLog.RevertTarget fresh = plan.targets().get("p/Fresh");
		assertEquals(ChangesetLog.RevertTargetKind.EFF0, fresh.kind(),
		 "a class never modified at or before seq 32 must still revert to EFF0");
		assertArrayEquals(freshEff0, fresh.bytes());
	}

	/**
	 * In-window forward-revert to Eff_0 must resolve with RevertTargetKind.EFF0 (symmetric with
	 * evictedFrontiers): if seq 1 edits Z, seq 2 introduces Foo (Eff_0 -> V1), seq 3 forward-reverts
	 * to seq 1 (restoring Foo to Eff_0), and seq 4 edits Foo -> V2, then reverting to in-window seq 3
	 * must classify Foo as EFF0 (not GENERATION, which would fail AlignmentMetaStore.hasGeneration).
	 */
	@Test
	void inWindowForwardRevertToEff0PreservesEff0TargetKind() {
		ChangesetLog log = ChangesetLog.INSTANCE;
		byte[] fooEff0 = bytes("foo-eff0");
		byte[] fooV1 = bytes("foo-v1");
		byte[] fooV2 = bytes("foo-v2");

		commit(log, "r1", "p/Z", bytes("z-eff0"), bytes("z-v1"));
		commit(log, "r2", "p/Foo", fooEff0, fooV1);

		ChangesetLog.RevertPlan toOne = log.revertPlan(SCOPE, 1L);
		assertEquals(ChangesetLog.RevertTargetKind.EFF0, toOne.targets().get("p/Foo").kind());
		Changeset forward = log.appendForwardRevert(SCOPE, toOne, "revert-to-1",
		 Changeset.currentAlgoVersion(), "", Changeset.PatchTiming.AFTER_COMMIT);
		assertEquals(3L, forward.seq());

		commit(log, "r4", "p/Foo", fooV2);
		assertTrue(log.bySeq(SCOPE, 3L).isPresent(), "precondition: forward-revert seq 3 is still in window");

		ChangesetLog.RevertPlan toForward = log.revertPlan(SCOPE, 3L);
		ChangesetLog.RevertTarget foo = toForward.targets().get("p/Foo");
		assertEquals(ChangesetLog.RevertTargetKind.EFF0, foo.kind(),
		 "in-window forward-revert entry at Eff_0 must resolve as EFF0, not GENERATION");
		assertArrayEquals(fooEff0, foo.bytes());
		assertEquals(ChangesetLog.effSha256(fooEff0), foo.effHash());
	}

	/**
	 * A single oversized Eff blob larger than remold.vcs.eff_bytes cannot be retained; rejecting it
	 * must NOT first evict all previously retained blobs from effBlobs.
	 */
	@Test
	void oversizedEffBlobDoesNotEvictExistingRetainedBlobs() {
		System.setProperty("remold.vcs.eff_bytes", "64");
		ChangesetLog log = ChangesetLog.INSTANCE;
		byte[] smallEff0 = bytes("small-0");
		byte[] smallV1 = bytes("small-1");
		byte[] smallV2 = bytes("small-2");
		byte[] hugeV1 = bytes("H".repeat(128));

		commit(log, "r1", "p/Small", smallEff0, smallV1);
		commit(log, "r2", "p/Small", smallV2);
		long heldBefore = log.effBytesHeld();
		assertEquals(smallEff0.length + smallV1.length + smallV2.length, heldBefore);
		assertEquals(0, log.effDroppedCount());

		commit(log, "r3", "p/Huge", null, hugeV1);

		assertEquals(1, log.effDroppedCount(), "only the oversized blob itself should be dropped");
		assertEquals(heldBefore, log.effBytesHeld(), "existing retained blobs must not be evicted");
		assertArrayEquals(smallEff0, log.effBlob(ChangesetLog.effSha256(smallEff0)));
		assertArrayEquals(smallV1, log.effBlob(ChangesetLog.effSha256(smallV1)));
		assertArrayEquals(smallV2, log.effBlob(ChangesetLog.effSha256(smallV2)));
		assertNull(log.effBlob(ChangesetLog.effSha256(hugeV1)));
	}
}
