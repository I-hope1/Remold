package probe;

import java.lang.instrument.Instrumentation;

/** Minimal agent: exposes {@link Instrumentation} so scenarios can issue a real redefineClasses. */
public final class Agent {
	public static volatile Instrumentation INST;

	private Agent() {
	}

	public static void premain(String args, Instrumentation inst) {
		INST = inst;
	}

	public static void agentmain(String args, Instrumentation inst) {
		INST = inst;
	}
}
