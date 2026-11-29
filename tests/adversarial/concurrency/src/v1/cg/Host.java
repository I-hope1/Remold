package cg;

/**
 * Concurrency fixture: business threads read/write this host while it is hot-swapped.
 *
 * <p>{@code bump()} and {@code snapshot()} are {@code synchronized} on purpose: the version pair
 * ({@code seq}, {@code val}) must be readable without a torn interleaving, so any observed
 * {@code val != seq * 2} is a real corruption (hot-swap side effect), not a fixture race.</p>
 */
public class Host {
    public volatile int seq;
    public volatile long val;
    public Object[] payload;

    public Host() {
        this.payload = new Object[] { new byte[1024], "payload", new int[] { 1, 2, 3 } };
    }

    public synchronized void bump() {
        int s = seq + 1;
        val = s * 2L;
        seq = s;
    }

    public synchronized String snapshot() {
        return "v1:" + seq + ":" + val;
    }

    public String tag() {
        return "host-v1";
    }

    public boolean payloadOk() {
        return payload != null && payload.length == 3 && "payload".equals(payload[1])
            && payload[2] instanceof int[] && ((int[]) payload[2]).length == 3;
    }
}
