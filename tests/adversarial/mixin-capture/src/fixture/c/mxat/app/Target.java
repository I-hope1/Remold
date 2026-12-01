package mxat.app;

/**
 * The host. Each candidate differs only in the way the round needs: {@code v1} is the baseline, {@code reject}
 * deletes a field (the layout gate refuses a named class that removes a field), {@code c} keeps the field and changes
 * only the body - the shape the product's recovery instruction asks for.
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

	public int count() {
		return count;
	}

	public static String trace() {
		return TRACE.toString();
	}

	public static void reset() {
		TRACE.setLength(0);
	}
}
