package so;

/** V2 of {@link NoUid}: adds a field, which also changes the computed serialVersionUID. */
public class NoUid implements java.io.Serializable {
    public int id = 1;
    public String tag = "t1";
    public int extra = 100;
}
