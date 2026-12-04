package r42real;

/** A hot update that removes nothing: same fields, different method body. Must be accepted. */
public class Victim {
	public int a = 1;
	public int b = 2;

	public int sum() { return a * 10 + b; }
}
