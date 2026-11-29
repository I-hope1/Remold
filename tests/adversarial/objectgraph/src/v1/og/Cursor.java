package og;

/** Field-deletion host: {@code legacy} disappears in the next version (field-only change). */
public class Cursor {
    public int hp = 5;
    public int legacy = 42;
    public String name = "c";

    public Cursor() {
    }

    public int hpValue() { return hp; }

    public String describe() { return "cursor-v1/" + name + "/" + hp; }
}
