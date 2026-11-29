package cg;

import java.io.Serializable;

/** V2: adds {@code b} with initializer 7; {@code serialVersionUID} unchanged. */
public class Record implements Serializable {
    private static final long serialVersionUID = 1L;

    public int a = 1;
    public String name = "n1";
    public int b = 7;

    public String describe() {
        return "rec-v2:" + a + ":" + name + ":" + b;
    }
}
