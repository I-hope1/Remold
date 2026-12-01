package mxat.app;

/**
 * The host. Recovery candidate: {@code tag()} is kept (the reader outside the batch is satisfied) and only the body changes.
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
		return "v3";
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
