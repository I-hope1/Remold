package mxat.app;

/**
 * The woven host. It lives outside the mixin package because Mixin refuses to transform a class that sits in a
 * declared mixin package. Its own trace is the only oracle this carrier trusts: the target writes its own
 * {@code enter}/{@code body}/{@code exit} and the handler only appends a marker, so a marker that appears can only
 * come from code that Mixin actually injected into this class.
 */
public class Target {

	public static final StringBuilder TRACE = new StringBuilder();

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

	public static String trace() {
		return TRACE.toString();
	}

	public static void reset() {
		TRACE.setLength(0);
	}
}
