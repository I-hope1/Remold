package og;

/** Irrelevant-input control: same field descriptor as v1, only {@link #describe()} changed. */
public class Slot2 {
    public String slot = "v1-default";

    public Object peek() { return slot; }

    public String describe() { return "slot2-v1x/" + slot; }
}
