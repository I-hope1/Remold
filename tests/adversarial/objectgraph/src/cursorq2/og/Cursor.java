package og;

/** Delete {@code legacy} and add {@code q} without an initializer in the same round. */
public class Cursor {
    public int hp = 5;
    public int q;
    public String name = "c";

    public Cursor() {
    }

    public int hpValue() { return hp; }

    public String describe() { return "cursor-q2/" + name + "/" + hp; }
}
