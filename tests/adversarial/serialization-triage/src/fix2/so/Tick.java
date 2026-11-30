package so;

/** V2 of {@link Tick}: adds {@code extra} with a non-default initializer, UID stays 1. */
public class Tick implements java.io.Serializable {
    private static final long serialVersionUID = 1L;

    public int id = 1;
    public String tag = "t1";
    public int extra = 100;
}
