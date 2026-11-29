package og;

/** Version 2: {@code Object -> String} with a new constant initializer. */
public class Slot {
    public String slot = "v2-fresh";

    public Object peek() { return slot; }

    public String describe() { return "slot-v2/" + slot; }
}
