package og;

import java.util.List;

/** Version 3: {@code gen} changes again ({@code long -> String}), plus a second new field. */
public class Node {
    public String name = "n";
    public String gen = "v3";
    public long added = 7L;
    public int bonus = 9;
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

    public String describe() { return "node-v3/" + name + "/" + gen; }
}
