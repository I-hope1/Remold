package og;

import java.util.List;

/** Irrelevant-input control: v1 fields and descriptors, only {@link #describe()} changed. */
public class Node {
    public String name = "n";
    public int gen = 1;
    public int keep = 5;
    public Node next;
    public Node peer;
    public Node[] children;
    public List<String> tags;
    public Object link;

    public Node() {
    }

    public Node(String name) {
        this.name = name;
    }

    public String name() { return name; }
    public Object genValue() { return gen; }
    public int keepValue() { return keep; }
    public Node next() { return next; }
    public Node peer() { return peer; }
    public Node[] children() { return children; }
    public List<String> tags() { return tags; }
    public Object link() { return link; }

    public String describe() { return "node-v1x/" + name + "/" + gen; }
}
