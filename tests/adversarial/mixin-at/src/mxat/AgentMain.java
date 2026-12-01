package mxat;

import java.lang.instrument.Instrumentation;

/**
 * Minimal premain agent for this carrier: the probe needs {@link Instrumentation} to apply the woven bytes the way the
 * production hot swap does ({@code redefineClasses}). It deliberately does nothing else - no Remold agent, no patches -
 * so a green here cannot be explained by anything but Mixin's own weaving.
 */
public final class AgentMain {

	public static volatile Instrumentation INST;

	private AgentMain() {
	}

	public static void premain(String args, Instrumentation inst) {
		INST = inst;
	}
}
