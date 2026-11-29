package og;

/** Version 2: structural change only - one new instance field, no other edit. */
public class SLeaf extends SBase {
    public int x = 300;
    public int lx = 30;
    public int extra = 7;

    public int leafVal() { return x; }
    public String leafTag() { return "sleaf-v2"; }
}
