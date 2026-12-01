package mxat.app;

/**
 * Refused candidate: the method the carrier's own probe calls is gone. That reader is outside the batch, so the layout
 * gate has to refuse the removal instead of letting the caller fail later with NoSuchMethodError.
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
		return "v2";
	}

	public static String trace() {
		return TRACE.toString();
	}

	public static void reset() {
		TRACE.setLength(0);
	}
}
