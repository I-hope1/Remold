package probe;

/**
 * Dynamic-proxy target fixture, V1. V2 changes only {@code name()}'s body; the proxy is created
 * before the redefine, so the proxy's dispatch path and the cached interface {@code Method} handle
 * are the "old call paths" under test.
 */
public class Impl implements Svc {
	@Override
	public String name() {
		return "v1";
	}
}
