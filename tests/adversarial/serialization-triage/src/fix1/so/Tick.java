package so;

/**
 * Serialization fixture with a PINNED serialVersionUID: adding a field in v2 must stay compatible, so a
 * mismatch observed after a redefine cannot be blamed on the UID (that is what {@link NoUid} is for).
 */
public class Tick implements java.io.Serializable {
    private static final long serialVersionUID = 1L;

    public int id = 1;
    public String tag = "t1";
}
