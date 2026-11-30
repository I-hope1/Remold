package so;

/**
 * Negative-control fixture: NO explicit serialVersionUID, so the computed UID is a function of the shape.
 * Adding a field in v2 therefore MUST invalidate old streams - if an old stream still reads fine after the
 * round, the receiver used a stale descriptor instead of the new class (that is the H2/H3 discriminator).
 */
public class NoUid implements java.io.Serializable {
    public int id = 1;
    public String tag = "t1";
}
