package og;

/** Reference type change host: v1 keeps an {@code Integer} in {@code label}. */
public class Tagged {
    public Integer label = 7;
    public int keep = 5;

    public Object labelValue() { return label; }

    public String describe() { return "tagged-v1/" + label; }
}
