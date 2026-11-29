package og;

import java.util.List;

/**
 * Version 2: {@code gen} changes descriptor {@code int -> long} (reset to the new constructor
 * initializer, old value is <b>not</b> migrated) and the class gains {@code added}.
 */
public class Node {
    public String name = "n";
    public long gen = 2L;
    public long added = 7L;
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

    public String describe() { return "node-v2/" + name + "/" + gen; }
}
