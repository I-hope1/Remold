package og;

/** Add-field-only variant: same shape as v1 plus one new instance field with an initializer. */
public class Meter {
    public int gen = 1;
    public int keep = 5;
    public String name = "m";
    public long added = 7L;

    public Meter() {
    }

    public Meter(String name) {
        this.name = name;
    }

    public Object genValue() { return gen; }
    public int keepValue() { return keep; }
    public String name() { return name; }

    public String describe() { return "meter-add2/" + name + "/" + gen; }
}
