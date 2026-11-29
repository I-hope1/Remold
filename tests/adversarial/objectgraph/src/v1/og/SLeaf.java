package og;

/** Declares a field with the same name and descriptor as its ancestor ({@code SBase.x}). */
public class SLeaf extends SBase {
    public int x = 300;
    public int lx = 30;

    public int leafVal() { return x; }
    public String leafTag() { return "sleaf-v1"; }
}
