package cg;

import java.io.Serializable;

/** Serialization fixture (plain): V2 adds a field but keeps {@code serialVersionUID}. */
public class Record implements Serializable {
    private static final long serialVersionUID = 1L;

    public int a = 1;
    public String name = "n1";

    public String describe() {
        return "rec-v1:" + a + ":" + name;
    }
}
