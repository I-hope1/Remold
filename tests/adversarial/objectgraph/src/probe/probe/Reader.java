package probe;

import og.Cursor;
import og.FlagHost;
import og.Holder;
import og.Meter;
import og.Node;
import og.Tagged;

/**
 * Out-of-batch caller compiled against v1. Every method here calls only descriptors that stay
 * identical across all fixture versions, so a hotswap must keep it linking (runtime consistency
 * oracle). Values are read through the host's own accessors, never through cached field offsets.
 */
public final class Reader {
    private Reader() {
    }

    public static Object meterGen(Meter m) { return m.genValue(); }
    public static String meterDescribe(Meter m) { return m.describe(); }
    public static int meterKeep(Meter m) { return m.keepValue(); }

    public static Object taggedLabel(Tagged t) { return t.labelValue(); }
    public static String taggedDescribe(Tagged t) { return t.describe(); }

    public static int cursorHp(Cursor c) { return c.hpValue(); }
    public static String cursorDescribe(Cursor c) { return c.describe(); }

    public static String nodeName(Node n) { return n.name(); }
    public static Object nodeGen(Node n) { return n.genValue(); }
    public static Node nodeNext(Node n) { return n.next(); }
    public static int nodeKeep(Node n) { return n.keepValue(); }
    public static String nodeDescribe(Node n) { return n.describe(); }

    public static String holderDescribe(Holder h) { return h.describe(); }
    public static String flagDescribe(FlagHost f) { return f.describe(); }
}
