package og;

import java.util.LinkedHashMap;
import java.util.Map;

public class Holder {
    public Node root;
    public Map<String, Node> index = new LinkedHashMap<>();
    public String tag = "h1";
    public int epoch = 2;

    public String describe() {
        return "holder-v2/" + tag + "/" + (root == null ? "none" : root.name());
    }
}
