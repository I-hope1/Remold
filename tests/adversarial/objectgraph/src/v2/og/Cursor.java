package og;

/** Version 2: {@code legacy} and {@code legacyView()} are removed. */
public class Cursor {
    public int hp = 5;
    public String name = "c";

    public Cursor() {
    }

    public int hpValue() { return hp; }

    public String describe() { return "cursor-v2/" + name + "/" + hp; }
}
