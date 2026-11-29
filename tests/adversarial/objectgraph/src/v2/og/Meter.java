package og;

/** Version 2: {@code gen} changes descriptor {@code int -> long} with a new initializer of 2. */
public class Meter {
    public long gen = 2L;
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

    public String describe() { return "meter-v2/" + name + "/" + gen; }
}
