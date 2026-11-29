package og;

import java.util.LinkedHashMap;
import java.util.Map;

/** Irrelevant-input control: v1 fields and descriptors, only {@link #describe()} changed. */
public class Holder {
    public Node root;
    public Map<String, Node> index = new LinkedHashMap<>();
    public String tag = "h1";

    public String describe() {
        return "holder-v1x/" + tag + "/" + (root == null ? "none" : root.name());
    }
}
