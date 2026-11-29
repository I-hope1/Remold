package og;

import remold.annotation.RemoldReinit;

/** Type change on an explicit reinit field whose initializer cannot be extracted. */
public class Boxed {
    @RemoldReinit
    public long val;

    public Boxed(long val) {
        this.val = val;
    }

    public Boxed(int val) {
        this.val = val;
    }

    public Object valValue() { return val; }
}
