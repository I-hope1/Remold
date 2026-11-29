package probe.soak;

/** Unrelated-input control: hotswap this class only; the Host oracle must not move. */
public class Bystander {

	public int value() {
		return 1;
	}
}
