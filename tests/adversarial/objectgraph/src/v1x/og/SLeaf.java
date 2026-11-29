package og;

/** Irrelevant-input control: same fields as v1, one method body changed (no new field). */
public class SLeaf extends SBase {
    public int x = 300;
    public int lx = 30;

    public int leafVal() { return x; }
    public String leafTag() { return "sleaf-v1x"; }
}
