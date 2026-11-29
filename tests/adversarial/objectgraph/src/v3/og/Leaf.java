package og;

public class Leaf extends Node {
    public int extra = 10;

    public Leaf() {
    }

    public Leaf(String name) {
        super(name);
    }

    public int extraValue() { return extra; }

    @Override
    public String describe() { return "leaf-v3/" + name() + "/" + genValue(); }
}
