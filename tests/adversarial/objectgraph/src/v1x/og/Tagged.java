package og;

/** Irrelevant-input control: same field descriptors as v1, one method body changed. */
public class Tagged {
    public Integer label = 7;
    public int keep = 5;

    public Object labelValue() { return label; }

    public String describe() { return "tagged-v1x/" + label; }
}
