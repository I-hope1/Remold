package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

import remold.RemoldAgent.LayoutAction;
import remold.RemoldAgent.LayoutDecision;
import remold.RemoldAgent.Liveness;
import remold.RemoldAgent.RemovedMemberScan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for layout decision safety-gate combinations, summary verdict notes,
 * and orphan lambda body retention bootstrap-method checks.
 */
class LayoutDecisionAndOrphanRetentionAuditTest {

	@Test
	void hasPureRemovedFieldDistinguishesMixedChangesFromPureTypeChange() {
		assertTrue(LayoutGate.hasPureRemovedField(List.of("- removed")));
		assertTrue(LayoutGate.hasPureRemovedField(List.of("- a", "+ a", "- removed")));
		assertTrue(LayoutGate.hasPureRemovedField(List.of("- a", "+ a", "- *removedStatic")));
		assertFalse(LayoutGate.hasPureRemovedField(List.of("- a", "+ a")));
		assertFalse(LayoutGate.hasPureRemovedField(List.of("+ added")));
		assertFalse(LayoutGate.hasPureRemovedField(List.of()));
	}

	@Test
	void mixedTypeChangeAndPureFieldRemovalRefusesWhenReaderScanDidNotComplete() {
		List<String> mixed = List.of("- a", "+ a", "- removed");
		Set<String> batch = Set.of("pkg.Mixed");

		LayoutDecision noneLive = LayoutDecisionEngine.decide(
			"pkg.Mixed", mixed, LayoutGate.MODE_REJECT, Liveness.NONE, batch,
			RemovedMemberScan.NOT_SCANNED);
		assertEquals(LayoutAction.REJECT, noneLive.action(),
			"must not waive a pure removed field when reader scan is incomplete");
		assertNotNull(noneLive.reason());
		assertTrue(noneLive.reason().contains("reader scan could not complete"), noneLive.reason());

		LayoutDecision withLive = LayoutDecisionEngine.decide(
			"pkg.Mixed", mixed, LayoutGate.MODE_REJECT, Liveness.LIVE, batch,
			RemovedMemberScan.NOT_SCANNED);
		assertEquals(LayoutAction.REJECT, withLive.action(),
			"must not waive-reinit a pure removed field when reader scan is incomplete");
		assertNotNull(withLive.reason());
		assertTrue(withLive.reason().contains("reader scan could not complete"), withLive.reason());

		// Pure field type change without any pure removal keeps existing behavior.
		LayoutDecision pureTypeChange = LayoutDecisionEngine.decide(
			"pkg.Pure", List.of("- a", "+ a"), LayoutGate.MODE_REJECT, Liveness.NONE, Set.of("pkg.Pure"),
			RemovedMemberScan.NOT_SCANNED);
		assertEquals(LayoutAction.WAIVE, pureTypeChange.action());
	}

	@Test
	void skipVerdictForLayoutPreservesScanIncompleteAndReaderFindingsNotes() {
		Set<String> batch = Set.of("pkg.Target");

		// 1. Removed method with incomplete scan must surface "(reader scan could not complete)".
		RemovedMemberScan unscannedMethod = RemovedMemberScan.unscanned(true, false, List.of());
		LayoutDecision methodUnscanned = LayoutDecisionEngine.decide(
			"pkg.Target", List.of(), LayoutGate.MODE_REJECT, Liveness.NONE, batch, unscannedMethod);
		assertEquals(LayoutAction.REJECT, methodUnscanned.action());
		String verdictUnscannedMethod = LayoutDecisionEngine.skipVerdictForLayout(methodUnscanned, unscannedMethod);
		assertTrue(verdictUnscannedMethod.contains("(reader scan could not complete)"), verdictUnscannedMethod);

		// 2. Removed method with known readers must surface reader names even though d.reason() is non-null.
		RemovedMemberScan methodReaders = new RemovedMemberScan(
			true, List.of("pkg.CallerA"), List.of(), true, false, List.of());
		LayoutDecision methodBlocked = LayoutDecisionEngine.decide(
			"pkg.Target", List.of(), LayoutGate.MODE_REJECT, Liveness.NONE, batch, methodReaders);
		assertEquals(LayoutAction.REJECT, methodBlocked.action());
		String verdictMethodReaders = LayoutDecisionEngine.skipVerdictForLayout(methodBlocked, methodReaders);
		assertTrue(verdictMethodReaders.contains("pkg.CallerA"), verdictMethodReaders);
		assertFalse(verdictMethodReaders.contains("reader scan could not complete"), verdictMethodReaders);

		// 3. Type-changed field with known readers must surface reader names.
		RemovedMemberScan typeReaders = new RemovedMemberScan(
			true, List.of("pkg.FieldReader"), List.of(), false, false, List.of());
		LayoutDecision typeBlocked = LayoutDecisionEngine.decide(
			"pkg.Target", List.of("- count", "+ count"), LayoutGate.MODE_REJECT, Liveness.LIVE, batch, typeReaders);
		assertEquals(LayoutAction.REJECT, typeBlocked.action());
		String verdictTypeReaders = LayoutDecisionEngine.skipVerdictForLayout(typeBlocked, typeReaders);
		assertTrue(verdictTypeReaders.contains("pkg.FieldReader"), verdictTypeReaders);

		// 4. Unextractable initializer rejection must NOT falsely claim reader scan could not complete.
		LayoutDecision unextractable = LayoutDecisionEngine.decide(
			"pkg.Target", List.of("- count", "+ count"), LayoutGate.MODE_REJECT, Liveness.LIVE, batch,
			RemovedMemberScan.NOT_SCANNED, null, Set.of("count"), Map.of("count", "constructor param"));
		assertEquals(LayoutAction.REJECT, unextractable.action());
		String verdictUnextractable = LayoutDecisionEngine.skipVerdictForLayout(
			unextractable, RemovedMemberScan.NOT_SCANNED);
		assertFalse(verdictUnextractable.contains("reader scan could not complete"), verdictUnextractable);
	}

	@Test
	void orphanBodyRetentionRejectsRemovedSelfDeclaredBootstrapMethod() {
		String bsmDesc = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;";
		ClassNode oldClass = new ClassNode();
		oldClass.name = "pkg/Host";
		oldClass.methods.add(new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "customBsm", bsmDesc, null, null));

		ClassNode newClassRemovedBsm = new ClassNode();
		newClassRemovedBsm.name = "pkg/Host";

		ClassNode newClassKeptBsm = new ClassNode();
		newClassKeptBsm.name = "pkg/Host";
		newClassKeptBsm.methods.add(new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "customBsm", bsmDesc, null, null));

		MethodNode body = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "lambda$run$0", "()V", null, null);
		Handle bsmHandle = new Handle(Opcodes.H_INVOKESTATIC, "pkg/Host", "customBsm", bsmDesc, false);
		body.instructions.add(new InvokeDynamicInsnNode("call", "()V", bsmHandle));
		body.instructions.add(new InsnNode(Opcodes.RETURN));

		String rejected = OrphanBodyRetention.rejectionReason(oldClass, newClassRemovedBsm, body, Set.of());
		assertNotNull(rejected, "must reject retained body whose own-class invokedynamic bootstrap method was removed");
		assertTrue(rejected.contains("customBsm"), rejected);

		String allowed = OrphanBodyRetention.rejectionReason(oldClass, newClassKeptBsm, body, Set.of());
		assertNull(allowed, "must allow retained body when own-class bootstrap method still exists");
	}
}
