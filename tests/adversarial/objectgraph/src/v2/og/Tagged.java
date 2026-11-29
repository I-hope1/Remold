package og;

/** Version 2: {@code label} changes descriptor {@code Integer -> String}. */
public class Tagged {
    public String label = "v2";
    public int keep = 5;

    public Object labelValue() { return label; }

    public String describe() { return "tagged-v2/" + label; }
}
