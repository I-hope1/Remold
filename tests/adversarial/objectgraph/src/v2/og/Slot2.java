package og;

/** Version 2: {@code String -> Object} with a new constant initializer. */
public class Slot2 {
    public Object slot = "v2-fresh";

    public Object peek() { return slot; }

    public String describe() { return "slot2-v2/" + slot; }
}
