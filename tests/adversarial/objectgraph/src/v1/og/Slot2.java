package og;

/** Grid 3 host: the field descriptor widens the other way, String to Object. */
public class Slot2 {
    public String slot = "v1-default";

    public Object peek() { return slot; }

    public String describe() { return "slot2-v1/" + slot; }
}
