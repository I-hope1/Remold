package og;

/** Polymorphic graph member: a {@link Node} subclass that overrides {@link #describe()}. */
public class Leaf extends Node {
    public int extra = 10;

    public Leaf() {
    }

    public Leaf(String name) {
        super(name);
    }

    public int extraValue() { return extra; }

    @Override
    public String describe() { return "leaf-v1/" + name() + "/" + genValue(); }
}
