package og;

/** Irrelevant-input control: same fields as v1 (nothing removed), one method body changed. */
public class Cursor {
    public int hp = 5;
    public int legacy = 42;
    public String name = "c";

    public Cursor() {
    }

    public int hpValue() { return hp; }

    public String describe() { return "cursor-v1x/" + name + "/" + hp; }
}
