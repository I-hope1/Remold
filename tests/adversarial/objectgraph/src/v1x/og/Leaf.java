package og;

/** Irrelevant-input control: v1 fields and descriptors, only {@link #describe()} changed. */
public class Leaf extends Node {
    public int extra = 10;

    public Leaf() {
    }

    public Leaf(String name) {
        super(name);
    }

    public int extraValue() { return extra; }

    @Override
    public String describe() { return "leaf-v1x/" + name() + "/" + genValue(); }
}
