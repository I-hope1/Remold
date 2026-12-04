package r42real;

/** Reads only {@code a}: deleting {@code b} is provably without readers. */
public class ReaderB {
	public int read(Victim v) { return v.a; }
}
