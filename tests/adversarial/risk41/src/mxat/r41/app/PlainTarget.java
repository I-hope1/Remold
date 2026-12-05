package mxat.r41.app;

/**
 * Control 1: an ordinary named class with no anonymous inner class anywhere. The Mixin below injects into its
 * {@code poke()} exactly the way the anonymous-class fixture does, so a successful weave here means the config,
 * the service, the phase and the injection descriptor are all fine and the failure is specific to the other case.
 */
public class PlainTarget {

	public String poke() {
		return "plain-body";
	}
}
