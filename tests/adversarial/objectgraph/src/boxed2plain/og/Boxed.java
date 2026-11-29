package og;

/** Same type change without the explicit reinit annotation (control for the reject rule). */
public class Boxed {
    public long val;

    public Boxed(long val) {
        this.val = val;
    }

    public Boxed(int val) {
        this.val = val;
    }

    public Object valValue() { return val; }
}
