package cg;

import java.io.Serializable;

/** Serialization fixture (readObject): V2 adds a field and fills it in {@code readObject}. */
public class Safe implements Serializable {
    private static final long serialVersionUID = 1L;

    public int a = 1;
    public String name = "n1";

    public String describe() {
        return "safe-v1:" + a + ":" + name;
    }
}
