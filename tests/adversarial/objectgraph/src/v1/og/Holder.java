package og;

import java.util.LinkedHashMap;
import java.util.Map;

/** Cross-object-graph root: holds a node plus an index map into the graph. */
public class Holder {
    public Node root;
    public Map<String, Node> index = new LinkedHashMap<>();
    public String tag = "h1";

    public String describe() {
        return "holder-v1/" + tag + "/" + (root == null ? "none" : root.name());
    }
}
