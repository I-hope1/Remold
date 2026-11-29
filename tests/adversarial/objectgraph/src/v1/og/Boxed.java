package og;

/** Constructor-parameter field: no field initializer exists in any constructor. */
public class Boxed {
    public int val;

    public Boxed(int val) {
        this.val = val;
    }

    public Object valValue() { return val; }
}
