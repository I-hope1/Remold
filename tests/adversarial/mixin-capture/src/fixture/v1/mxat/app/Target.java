package mxat.app;

/**
 * The host. Baseline candidate: the carrier's own probe calls {@code tag()} on every observation, so that method has a real reader outside the batch.
 */
public class Target {

	public static final StringBuilder TRACE = new StringBuilder();

	public int count = 7;

	public String run() {
		TRACE.append("enter;");
		String result = body();
		TRACE.append("exit;");
		return result;
	}

	String body() {
		TRACE.append("body;");
		return "v1";
	}

	public String tag() {
		return "v1-tag";
	}

	public static String trace() {
		return TRACE.toString();
	}

	public static void reset() {
		TRACE.setLength(0);
	}
}
