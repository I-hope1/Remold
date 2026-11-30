package ic;

/**
 * Fixture whose fields are all at their type defaults: the exact pre-state an added field has right
 * after a redefinition, so a production conditional call site linked against it compares against the
 * type default like a real InitFix patch would.
 *
 * <p>Declared in v1 and v2 with identical shape: this fixture is never redefined, it only hosts the
 * field slots the linkage-faithful race drives.</p>
 */
public class Cas {

	public int i;
	public long l;
	public boolean b;
	public float f;
	public double d;
	public Object o;
	public static int si;
}
