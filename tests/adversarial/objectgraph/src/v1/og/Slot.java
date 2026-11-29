package og;

/** Grid 1/2 host: the field descriptor widens from Object to String. */
public class Slot {
    public Object slot = "v1-default";

    public Object peek() { return slot; }

    public String describe() { return "slot-v1/" + slot; }
}
