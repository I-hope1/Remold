package mxat.app;

/**
 * Refused candidate: the field keeps its name but changes its type. The layout gate refuses that outright - a live
 * instance still holds the old value in the old type, so reading it as the new type would be garbage. Nothing about
 * the mixin changes, so this round is purely about the host's own structural change.
 */
public class Target {

	public static final StringBuilder TRACE = new StringBuilder();

	public long count = 7L;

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

	public long count() {
		return count;
	}

	public static String trace() {
		return TRACE.toString();
	}

	public static void reset() {
		TRACE.setLength(0);
	}
}
