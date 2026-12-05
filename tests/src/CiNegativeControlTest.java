import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Temporary CI negative control (CI-X01-V1). This test exists to make the required PR gate fail on purpose once, so
 * that "a failing fast probe really blocks the required context" can be observed on a real run. It is removed by the
 * very next commit on the same branch, and the branch itself is deleted when the experiment ends.
 *
 * <p>The message is a sentinel on purpose: a red run that contains {@code __ci_negative_control__} was injected, not
 * caused by a broken gate.</p>
 */
public final class CiNegativeControlTest {

	@Test
	void injectedFailureMustBlockTheGate() {
		fail("__ci_negative_control__ CI-X01-V1 injected failure: this test is supposed to fail");
	}
}
