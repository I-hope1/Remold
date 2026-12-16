package remold.migration;

import java.util.Set;

/**
 * Immutable read-only snapshot of an existing instance's declared old-schema fields.
 *
 * <p>Never exposes the live target object reference ({@code this}), preventing user migration
 * code from mutating heap state before validation and controlled commit.</p>
 */
public interface OldStateSnapshot {

	boolean hasField(String name);

	Set<String> fieldNames();

	int getInt(String name);

	long getLong(String name);

	float getFloat(String name);

	double getDouble(String name);

	boolean getBoolean(String name);

	byte getByte(String name);

	short getShort(String name);

	char getChar(String name);

	Object getRef(String name);

	<T> T getRef(String name, Class<T> expectedType);
}
