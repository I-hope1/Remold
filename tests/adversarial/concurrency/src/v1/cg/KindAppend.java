package cg;

/** Enum fixture for the append-constant round (must be refused by the enum gate). */
public enum KindAppend {
    A, B;

    public String label() {
        return "append-v1";
    }
}
