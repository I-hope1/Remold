package probe;

import og.Cursor;

/**
 * Out-of-batch reader of the field that a deletion round removes: its constant pool holds
 * {@code Fieldref og/Cursor.legacy}. build.sh asserts this bytecode fact with javap, so the
 * "reader scan" input handed to the layout decision is honest, and after a forced redefine the
 * read must raise {@link NoSuchFieldError} (loud, never silent).
 */
public final class ReaderLegacy {
    private ReaderLegacy() {
    }

    public static int legacyOf(Cursor c) {
        return c.legacy;
    }
}
