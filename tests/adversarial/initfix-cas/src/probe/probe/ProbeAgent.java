package probe;

import java.lang.instrument.Instrumentation;

/**
 * Minimal premain agent: the probe loads the engine from source (so the bytes under test are this
 * checkout's), and only needs an {@link Instrumentation} to drive a real redefinition.
 */
public final class ProbeAgent {

	public static volatile Instrumentation INST;

	private ProbeAgent() {
	}

	public static void premain(String args, Instrumentation inst) {
		INST = inst;
	}
}
