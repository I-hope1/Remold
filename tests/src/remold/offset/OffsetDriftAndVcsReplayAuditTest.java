package remold.offset;

import org.junit.jupiter.api.Test;
import remold.vcs.Changeset;
import remold.vcs.ChangesetLog;
import remold.vcs.GenerationalFieldLedger;
import remold.vcs.GenerationalReplayGate;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回归测试：覆盖偏移漂移门（未复现子类精确绑定、无字段子类通配绑定与去重）、
 * OffsetScanner 空输入/空常量符号防御，以及代际回放门/台账边界条件。
 */
class OffsetDriftAndVcsReplayAuditTest {

	@Test
	void unpredictedDescendantWithExactBindingMustRejectInNonStrictMode() {
		OffsetScanner.Binding exact = new OffsetScanner.Binding(
			"com/example/Sub", "x",
			OffsetScanner.Kind.INSTANCE_OFFSET, OffsetScanner.Sink.STATIC_FIELD,
			"com/example/Holder", "X_OFF", "com/example/Holder.<clinit>:12",
			OffsetScanner.Confidence.EXACT
		);
		OffsetBindingIndex index = OffsetBindingIndex.from(List.of(exact));
		assertEquals(1, index.lookupAllForClass("com/example/Sub").size());

		LayoutPredictor.PredictionResult partial = LayoutPredictor.PredictionResult.partial(
			List.of(), List.of(), Set.of("com/example/Sub")
		);

		SuperclassDriftGate.DriftDecision decision = SuperclassDriftGate.checkLayoutDrift(
			"com/example/Base", partial, index, holder -> false, false, 0
		);

		assertFalse(decision.isSafe(), "unpredicted descendant with exact offset binding must be rejected");
		assertEquals(1, decision.hits().size());
		assertEquals("com/example/Sub", decision.hits().get(0).descendantClass());
		assertEquals("x", decision.hits().get(0).fieldName());
	}

	@Test
	void superclassDriftCatchesWildcardOnZeroFieldDescendantAndAvoidsDuplicateWildcards() {
		OffsetScanner.Binding wildcardZero = new OffsetScanner.Binding(
			"com/example/EmptySub", null,
			OffsetScanner.Kind.INSTANCE_OFFSET, OffsetScanner.Sink.STATIC_FIELD,
			"com/example/Holder", "ALL_EMPTY", "com/example/Holder.<clinit>:20",
			OffsetScanner.Confidence.WILDCARD_FIELD
		);
		OffsetScanner.Binding wildcardMulti = new OffsetScanner.Binding(
			"com/example/MultiSub", null,
			OffsetScanner.Kind.INSTANCE_OFFSET, OffsetScanner.Sink.STATIC_FIELD,
			"com/example/Holder", "ALL_MULTI", "com/example/Holder.<clinit>:21",
			OffsetScanner.Confidence.WILDCARD_FIELD
		);
		OffsetScanner.Binding exactMulti = new OffsetScanner.Binding(
			"com/example/MultiSub", "a",
			OffsetScanner.Kind.INSTANCE_OFFSET, OffsetScanner.Sink.STATIC_FIELD,
			"com/example/Holder", "A_OFF", "com/example/Holder.<clinit>:22",
			OffsetScanner.Confidence.EXACT
		);
		OffsetBindingIndex index = OffsetBindingIndex.from(List.of(wildcardZero, wildcardMulti, exactMulti));

		SuperclassDriftGate.DriftDecision decision = SuperclassDriftGate.checkSuperclassDrift(
			"com/example/Base",
			index,
			base -> Set.of("com/example/EmptySub", "com/example/MultiSub"),
			cls -> "com/example/MultiSub".equals(cls) ? List.of("a", "b", "c") : List.of(),
			holder -> false
		);

		assertFalse(decision.isSafe());
		// EmptySub: 1 wildcard hit; MultiSub: 1 wildcard hit (not duplicated 3x) + 1 exact hit for "a"
		assertEquals(3, decision.hits().size());
		assertTrue(decision.hits().stream().anyMatch(h ->
			"com/example/EmptySub".equals(h.descendantClass()) && "*".equals(h.fieldName())));
		assertEquals(1, decision.hits().stream().filter(h ->
			"com/example/MultiSub".equals(h.descendantClass()) && "*".equals(h.fieldName())).count());
		assertEquals(1, decision.hits().stream().filter(h ->
			"com/example/MultiSub".equals(h.descendantClass()) && "a".equals(h.fieldName())).count());

		// Null supplier/fieldProvider should not throw NPE
		assertTrue(SuperclassDriftGate.checkSuperclassDrift("com/example/Base", index, null, null, null).isSafe());
	}

	@Test
	void offsetScannerHandlesNullSymAndNullInputsGracefully() {
		assertEquals(OffsetScanner.Sym.UNK, OffsetScanner.Sym.c(null));
		assertFalse(OffsetScanner.Sym.c(null).isConst());

		OffsetScanner scanner = new OffsetScanner(name -> null);
		assertTrue(scanner.scan(null).isEmpty());
		assertTrue(scanner.scan(new byte[0]).isEmpty());
		assertSame(scanner.report(), scanner.scanAll(null));
		assertSame(scanner.report(), scanner.scanAll(Arrays.asList((String) null)));
	}

	@Test
	void generationalReplayGateRejectsOutOfRangeCharLiterals() {
		assertEquals(Integer.valueOf(65), GenerationalReplayGate.toBootstrapConstant("CHAR", "65", "C"));
		assertEquals(Integer.valueOf('A'), GenerationalReplayGate.toBootstrapConstant("CHAR", "A", "C"));
		assertNull(GenerationalReplayGate.toBootstrapConstant("CHAR", "-1", "C"));
		assertNull(GenerationalReplayGate.toBootstrapConstant("CHAR", "65536", "C"));
	}

	@Test
	void ledgerResolveReturnsMissWindowWhenTargetEvictedDespiteNewerFacts() {
		String prevWindow = System.getProperty("remold.vcs.changeset_window");
		ChangesetLog log = ChangesetLog.INSTANCE;
		GenerationalFieldLedger ledger = GenerationalFieldLedger.INSTANCE;
		ClassLoader loader = new ClassLoader(null) {};
		long scope = 999_186L;
		try {
			System.setProperty("remold.vcs.changeset_window", "2");
			log.reset();
			ledger.reset();

			String algo = Changeset.currentAlgoVersion();
			Map<String, Changeset.Entry> entries = Map.of(
				"com/example/Foo", new Changeset.Entry("com/example/Foo", "r1", "e1", "m1")
			);
			// Commit 3 generations with window=2 so seq=1 is evicted and only seq=2,3 remain
			log.commit(scope, "r1", entries, Changeset.Manifest.EMPTY, List.of(), algo, "b1", Changeset.PatchTiming.AFTER_COMMIT);
			log.commit(scope, "r2", entries, Changeset.Manifest.EMPTY, List.of(), algo, "b2", Changeset.PatchTiming.AFTER_COMMIT);
			Changeset cs3 = log.commit(scope, "r3", entries, Changeset.Manifest.EMPTY, List.of(), algo, "b3", Changeset.PatchTiming.AFTER_COMMIT);

			// Record a newer fact at seq=3 so history deque for Foo.v is non-empty
			GenerationalFieldLedger.RecordResult rr = ledger.record(
				loader,
				new GenerationalFieldLedger.LedgerKey(scope, "com/example/Foo", "v"),
				new GenerationalFieldLedger.GenRef(cs3.seq(), cs3.id()),
				new Changeset.ReplayFact("com/example/Foo", "v", "I", "L1", "1", "2", "INT", "test", "s", "m"),
				algo
			);
			assertEquals(GenerationalFieldLedger.RecordResult.ACCEPTED, rr);

			// Resolving evicted seq=1 must report MISS_WINDOW (not MISS_NO_FACT -> OBLIVIOUS)
			GenerationalFieldLedger.Resolved resolved = ledger.resolve(loader, log, scope, "com/example/Foo", "v", 1L);
			assertEquals(GenerationalFieldLedger.Resolution.MISS_WINDOW, resolved.resolution());
			assertTrue(GenerationalReplayGate.decide(resolved, "I", "INT").refused());
		} finally {
			if (prevWindow == null) System.clearProperty("remold.vcs.changeset_window");
			else System.setProperty("remold.vcs.changeset_window", prevWindow);
			log.reset();
			ledger.reset();
		}
	}
}
