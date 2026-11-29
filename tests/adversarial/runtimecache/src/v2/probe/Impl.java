package probe;

/** Dynamic-proxy target fixture, V2: {@code name()} returns "v2". */
public class Impl implements Svc {
	@Override
	public String name() {
		return "v2";
	}
}
