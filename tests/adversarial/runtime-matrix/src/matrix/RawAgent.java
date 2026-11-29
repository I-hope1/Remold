package matrix;

import java.lang.instrument.Instrumentation;

/** Handsfree premain agent for the raw runtime-matrix probe: it only publishes Instrumentation. */
public final class RawAgent {

	private static volatile Instrumentation instrumentation;

	private RawAgent() {
	}

	public static void premain(String args, Instrumentation inst) {
		instrumentation = inst;
	}

	public static Instrumentation instrumentation() {
		return instrumentation;
	}
}
