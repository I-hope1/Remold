package og;

/** Irrelevant-input control: identical fields to v1, only a method body changed. */
public class Meter {
    public int gen = 1;
    public int keep = 5;
    public String name = "m";

    public Meter() {
    }

    public Meter(String name) {
        this.name = name;
    }

    public Object genValue() { return gen; }
    public int keepValue() { return keep; }
    public String name() { return name; }

    public String describe() { return "meter-v1x/" + name + "/" + gen; }
}
