package remold.adversarial;

import org.junit.jupiter.api.Test;
import remold.adversarial.RejectVerdicts.Verdict;
import remold.adversarial.RejectVerdicts.Observation;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Truth table for the T10 verdict rules.
 *
 * <p>Why this exists: the subprocess probe cannot be run from a unit test (it needs
 * {@code -javaagent} and one JVM per entry), but the rule that turns observations into
 * PASS/REJECT/FAIL/CRASH is pure data. Testing it here pins the two properties that make the probe
 * non-vacuous:</p>
 *
 * <ul>
 *   <li><b>Rejections need an end state</b>: "the call threw" alone is not a REJECT — the old class
 *       must still work, the refused round must not claim a successful hotswap, and (for gate/ingest
 *       refusals) a valid payload must still be swappable afterwards.</li>
 *   <li><b>Controls must not pass by accident</b>: an {@code accept} entry whose payload never landed
 *       is a FAIL, so an "always reject" harness cannot turn the control group green.</li>
 * </ul>
 */
class RejectVerdictsTest {

	/** An observation that satisfies every reject-side requirement for a gate refusal. */
	private static Observation cleanGateRejection() {
		Observation o = new Observation();
		o.gateRejected = true;
		o.logText = "[BYTECODE-GATE] Skipping probe.victim.Victim: bad magic deadbeef (expected cafebabe)";
		o.oldValueKept = true;
		o.retryOk = true;
		o.residueFree = true;
		o.elapsedMs = 12;
		o.finalValue = "2";
		return o;
	}

	@Test
	void gateRefusalWithIntactOldVersionIsReject() {
		assertEquals(Verdict.REJECT, RejectVerdicts.classify("reject", "gate", "bad magic", cleanGateRejection()));
	}

	@Test
	void gateRefusalThatDamagedTheOldVersionIsFail() {
		Observation o = cleanGateRejection();
		o.oldValueKept = false;
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("reject", "gate", "bad magic", o));
	}

	@Test
	void gateRefusalWithoutRetryIsFail() {
		Observation o = cleanGateRejection();
		o.retryOk = false;
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("reject", "gate", "bad magic", o));
	}

	@Test
	void refusedRoundThatClaimedSuccessIsFail() {
		Observation o = cleanGateRejection();
		o.refusedRoundClaimedSuccess = true;
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("reject", "gate", "bad magic", o));
	}

	@Test
	void wrongRejectionReasonIsFail() {
		// The rejection must come from the mechanism the corpus declares, not from any other guard.
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("reject", "gate", "class file major", cleanGateRejection()));
	}

	@Test
	void jvmSourceRejectionDoesNotRequireRetryButRequiresJvmError() {
		Observation o = new Observation();
		o.oldValueKept = true;
		o.residueFree = true;
		o.jvmError = "VerifyError";
		o.logText = "[HOTSWAP-SKIPPED] probe.victim.Victim <- VerifyError";
		assertEquals(Verdict.REJECT, RejectVerdicts.classify("reject", "jvm", "VerifyError", o));

		o.jvmError = "";
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("reject", "jvm", "VerifyError", o));
	}

	@Test
	void gateRejectionIsNotAJvmSourceRejection() {
		Observation o = cleanGateRejection();
		o.jvmError = "VerifyError";
		// The corpus says the JVM must be the one refusing; a gate refusal means the corpus expectation
		// drifted (or the gate got stricter) and the entry needs re-classification, not a silent pass.
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("reject", "jvm", "VerifyError", o));
	}

	@Test
	void ingestDigestMismatchIsARejectionAndAMatchIsFail() {
		Observation o = new Observation();
		o.digestMismatch = true;
		o.oldValueKept = true;
		o.residueFree = true;
		o.retryOk = true; // ingest refusals must still allow a valid payload afterwards
		assertEquals(Verdict.REJECT, RejectVerdicts.classify("reject", "ingest", "-", o));

		o.digestMismatch = false;
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("reject", "ingest", "-", o));
	}

	@Test
	void acceptControlRequiresTheNewValue() {
		Observation o = new Observation();
		o.targetApplied = true;
		o.newValueOk = true;
		o.residueFree = true;
		o.finalValue = "2";
		assertEquals(Verdict.PASS, RejectVerdicts.classify("accept", "-", "-", o));

		o.newValueOk = false;
		o.finalValue = "1";
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("accept", "-", "-", o));
	}

	@Test
	void acceptControlFailsWhenNothingWasApplied() {
		// The negative control for "the harness is not an always-reject stub".
		Observation o = new Observation();
		o.targetApplied = false;
		o.newValueOk = true;
		o.residueFree = true;
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("accept", "-", "-", o));
	}

	@Test
	void containmentNeedsTheGoodCopyAndTheGateRefusal() {
		Observation o = new Observation();
		o.gateRejected = true;
		o.targetApplied = true;
		o.newValueOk = true;
		o.residueFree = true;
		assertEquals(Verdict.REJECT, RejectVerdicts.classify("containment", "gate", "-", o));

		o.gateRejected = false;
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("containment", "gate", "-", o));
	}

	@Test
	void determinismEntryNeedsTheClassToLand() {
		Observation o = new Observation();
		o.targetApplied = true;
		o.residueFree = true;
		assertEquals(Verdict.PASS, RejectVerdicts.classify("deterministic", "-", "-", o));
		o.targetApplied = false;
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("deterministic", "-", "-", o));
	}

	@Test
	void slowRefusalBreaksTheResourceBudget() {
		Observation o = cleanGateRejection();
		o.elapsedMs = 6000;
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("reject", "gate", "bad magic", o, 5000));
	}

	@Test
	void crashDominatesEveryOtherSignal() {
		Observation o = cleanGateRejection();
		o.crashed = true;
		assertEquals(Verdict.CRASH, RejectVerdicts.classify("reject", "gate", "bad magic", o));
	}

	@Test
	void residueFromARefusedPayloadIsFail() {
		Observation o = cleanGateRejection();
		o.residueFree = false;
		assertEquals(Verdict.FAIL, RejectVerdicts.classify("reject", "gate", "bad magic", o));
	}

	@Test
	void onlyPassAndRejectCountAsOk() {
		assertEquals(true, Verdict.PASS.ok());
		assertEquals(true, Verdict.REJECT.ok());
		assertEquals(false, Verdict.FAIL.ok());
		assertEquals(false, Verdict.CRASH.ok());
	}
}
