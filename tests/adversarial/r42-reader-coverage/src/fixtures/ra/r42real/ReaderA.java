package r42real;

/** Reads {@code b}, so deleting {@code b} is unsafe for this class. */
public class ReaderA {
	public int read(Victim v) { return v.b; }
}
