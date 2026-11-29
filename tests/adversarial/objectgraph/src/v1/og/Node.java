package og;

import java.util.List;

/**
 * Graph node used by the object-graph oracle (shared reference, cycle, array element,
 * nested collection, polymorphic reference and cross-object-graph reference).
 *
 * <p>Version 1: {@code gen} is {@code int}. The accessor signatures stay identical across
 * versions on purpose: the out-of-batch caller ({@code probe.Reader}) is compiled against v1
 * and must keep linking after every round, so only descriptors that never change are called.</p>
 */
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

    public String describe() { return "node-v1/" + name + "/" + gen; }
}
