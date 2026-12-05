package mxat.app;

/**
 * A reader that lives <b>outside the batch</b> and really references {@code Target.tag()} with an {@code invokevirtual}.
 *
 * <p>The probe's own call site cannot serve this purpose: the probe class sits in the carrier's build directory, which
 * is not under the host's class root, so the reader scan never sees it (measured: {@code roots=1 post=1} and the
 * removal was accepted). This class is copied into the row directory itself, which <i>is</i> the root, and loaded
 * before the refused round - so it is a project class in the reader universe with a real Methodref to the member the
 * refused candidate deletes.</p>
 */
public class OutsideReader {

	public String read(Target target) {
		return target.tag();
	}
}
