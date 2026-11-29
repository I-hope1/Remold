package cg;

/**
 * Version 2: adds instance field {@code added} (initializer 7) and changes two method bodies.
 * {@code bump()} keeps the same semantics so a running writer stays valid across the round.
 */
public class Host {
    public volatile int seq;
    public volatile long val;
    public Object[] payload;
    public int added = 7;

    public Host() {
        this.payload = new Object[] { new byte[1024], "payload", new int[] { 1, 2, 3 } };
    }

    public synchronized void bump() {
        int s = seq + 1;
        val = s * 2L;
        seq = s;
    }

    public synchronized String snapshot() {
        return "v2:" + seq + ":" + val + ":" + added;
    }

    public String tag() {
        return "host-v2";
    }

    public boolean payloadOk() {
        return payload != null && payload.length == 3 && "payload".equals(payload[1])
            && payload[2] instanceof int[] && ((int[]) payload[2]).length == 3;
    }
}
