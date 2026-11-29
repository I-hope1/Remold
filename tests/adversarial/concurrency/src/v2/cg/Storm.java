package cg;

/** V2 of the upstream control fixture: adds a field (schema change) and changes the body. */
public class Storm {
    public int value = 1;
    public int marker = 5;

    public String tag() {
        return "storm-v2";
    }
}
