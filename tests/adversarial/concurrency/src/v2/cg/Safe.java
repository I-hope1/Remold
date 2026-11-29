package cg;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serializable;

/** V2: adds {@code b} and fills it from {@code readObject} (old streams get 42, not 7). */
public class Safe implements Serializable {
    private static final long serialVersionUID = 1L;

    public int a = 1;
    public String name = "n1";
    public int b = 7;

    private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
        in.defaultReadObject();
        this.b = 42;
    }

    public String describe() {
        return "safe-v2:" + a + ":" + name + ":" + b;
    }
}
