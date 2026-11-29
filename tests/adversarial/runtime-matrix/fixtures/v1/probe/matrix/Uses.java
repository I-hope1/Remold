package probe.matrix;

/**
 * Pre-existing caller of a compile-time constant: {@code Host.LIMIT} is inlined here (10) at compile
 * time, so after a redefinition that changes the constant this caller keeps the old value. That is the
 * T12 "constant inlining survives a hotswap" reading, not a product judgement.
 */
public class Uses {

	public int limit() {
		return Host.LIMIT;
	}
}
