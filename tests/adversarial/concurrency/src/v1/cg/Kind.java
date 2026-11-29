package cg;

/** Enum fixture: only method bodies change across versions, the constant set stays {A, B, C}. */
public enum Kind {
    A, B, C;

    public String label() {
        return "kind-v1";
    }

    public int rank() {
        return 1;
    }
}
