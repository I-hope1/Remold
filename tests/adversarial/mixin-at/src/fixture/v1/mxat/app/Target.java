package mxat.app;

/**
 * The woven target. It lives outside the mixin package on purpose: Mixin refuses to transform a class that sits in a
 * package a config declared as its mixin package ("cannot be referenced directly"), which was measured the hard way.
 *
 * <p>Its trace is the whole oracle: the target appends {@code enter}/{@code body}/{@code exit} itself and the injected
 * handler appends {@code handler@<position>}, so the handler's position can only come from where Mixin injected.</p>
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
