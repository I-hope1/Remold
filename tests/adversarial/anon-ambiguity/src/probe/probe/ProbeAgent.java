package probe;

import java.lang.instrument.Instrumentation;

/**
 * Minimal premain agent: the probe loads the engine from source (so the aligner under test is this
 * checkout's bytes) and only needs an {@link Instrumentation} to drive real redefinitions.
 */
public final class ProbeAgent {

	public static volatile Instrumentation INST;

	private ProbeAgent() {
	}

	public static void premain(String args, Instrumentation inst) {
		INST = inst;
	}
}
