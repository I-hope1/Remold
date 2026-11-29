package og;

/** Irrelevant-input control: identical constant set, one added method only. */
public enum Flag {
    RED,
    GREEN;

    public String code() { return "fx-" + name(); }
}
