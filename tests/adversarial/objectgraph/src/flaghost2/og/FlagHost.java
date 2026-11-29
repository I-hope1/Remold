package og;

/** Recovery round after a rejected enum round: one ordinary new field, value kept usable. */
public class FlagHost {
    public Flag flag = Flag.RED;
    public int epoch = 3;

    public String describe() { return "flaghost-v2/" + flag; }
}
