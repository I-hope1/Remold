package og;

/** Holds a live reference to an enum constant (old-universe oracle). */
public class FlagHost {
    public Flag flag = Flag.RED;

    public String describe() { return "flaghost-v1/" + flag; }
}
