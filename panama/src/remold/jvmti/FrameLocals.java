package remold.jvmti;

import java.lang.foreign.MemorySegment;
import java.util.*;

/**
 * Local variables captured for one stack frame.
 * {@code depth} is the JVMTI depth at capture time (0 = topmost Java frame).
 */
public record FrameLocals(String className, long methodID, String methodName, String methodSignature, int depth, long location,
                          List<LocalVariable> locals) implements AutoCloseable {
	public void close() throws Exception {
		if (locals == null) return;
		Exception first = null;
		for (LocalVariable local : locals) {
			if (local == null) continue;
			try {
				local.close();
			} catch (Exception e) {
				if (first == null) {
					first = e;
				} else {
					first.addSuppressed(e);
				}
			}
		}
		if (first != null) throw first;
	}
}