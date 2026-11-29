package remold.adversarial;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Byte-level helpers shared by the T10 reject corpus generator, the subprocess probe and the
 * JUnit structural checks.
 *
 * <p>Everything here is a pure function of its inputs (no time, no locale, no randomness), so the
 * generated corpus is byte-for-byte reproducible: same fixture bytes in, same payload sha256 out.
 * That property is what lets the corpus live in git and still be regenerated/verified on every
 * probe run.</p>
 *
 * <p><b>Why a hand-written patcher instead of ASM</b>: the corpus must contain payloads that a
 * class-file library would refuse to <i>write</i> (illegal opcodes, out-of-range indices, lying
 * attribute lengths). ASM can read such bytes but cannot emit them, so the generator patches real
 * {@code javac} output at offsets discovered by {@link RejectClassFile}. Keeping the generator free
 * of ASM also keeps it runnable from a plain {@code javac} invocation (no dependency resolution in
 * {@code run.sh}).</p>
 */
public final class RejectBytes {

	private RejectBytes() { }

	/** Lower-case hex, no separators. */
	public static String hex(byte[] bytes) {
		StringBuilder sb = new StringBuilder(bytes.length * 2);
		for (byte b : bytes) {
			sb.append(Character.forDigit((b >> 4) & 0xF, 16));
			sb.append(Character.forDigit(b & 0xF, 16));
		}
		return sb.toString();
	}

	/** Lower-case hex of a big-endian u2/u4 read (for defect descriptions). */
	public static String hexU2(byte[] bytes, int offset) {
		return String.format("%04x", u2(bytes, offset));
	}

	public static byte[] sha256(byte[] bytes) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(bytes);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	public static String sha256Hex(byte[] bytes) {
		return hex(sha256(bytes));
	}

	public static String sha256Hex(byte[] bytes, int offset, int length) {
		byte[] slice = new byte[length];
		System.arraycopy(bytes, offset, slice, 0, length);
		return sha256Hex(slice);
	}

	public static byte[] utf8(String value) {
		return value.getBytes(StandardCharsets.UTF_8);
	}

	public static int u1(byte[] bytes, int offset) {
		requireRange(bytes, offset, 1);
		return bytes[offset] & 0xFF;
	}

	public static int u2(byte[] bytes, int offset) {
		requireRange(bytes, offset, 2);
		return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
	}

	public static int u4(byte[] bytes, int offset) {
		requireRange(bytes, offset, 4);
		return ((bytes[offset] & 0xFF) << 24) | ((bytes[offset + 1] & 0xFF) << 16)
			| ((bytes[offset + 2] & 0xFF) << 8) | (bytes[offset + 3] & 0xFF);
	}

	/** Patch one byte; returns the same array (callers clone first when the source must survive). */
	public static byte[] patchU1(byte[] bytes, int offset, int value) {
		requireRange(bytes, offset, 1);
		bytes[offset] = (byte) value;
		return bytes;
	}

	/** Patch a big-endian u2; returns the same array. */
	public static byte[] patchU2(byte[] bytes, int offset, int value) {
		if (value < 0 || value > 0xFFFF) throw new IllegalArgumentException("u2 out of range: " + value);
		requireRange(bytes, offset, 2);
		bytes[offset] = (byte) (value >>> 8);
		bytes[offset + 1] = (byte) value;
		return bytes;
	}

	/**
	 * Patch a big-endian u4. The value is an {@code int}, so callers pass e.g.
	 * {@code 0x7FFF0000} for "absurdly large declared length" without needing a {@code long} API.
	 */
	public static byte[] patchU4(byte[] bytes, int offset, int value) {
		requireRange(bytes, offset, 4);
		bytes[offset] = (byte) (value >>> 24);
		bytes[offset + 1] = (byte) (value >>> 16);
		bytes[offset + 2] = (byte) (value >>> 8);
		bytes[offset + 3] = (byte) value;
		return bytes;
	}

	public static byte[] writeU4(byte[] bytes, int offset, long value) {
		requireRange(bytes, offset, 4);
		bytes[offset] = (byte) (value >>> 24);
		bytes[offset + 1] = (byte) (value >>> 16);
		bytes[offset + 2] = (byte) (value >>> 8);
		bytes[offset + 3] = (byte) value;
		return bytes;
	}

	/** Full prefix copy of {@code length} bytes (a truncated class file). */
	public static byte[] truncate(byte[] bytes, int length) {
		if (length < 0 || length > bytes.length) {
			throw new IllegalArgumentException("truncate length " + length + " outside 0.." + bytes.length);
		}
		byte[] out = new byte[length];
		System.arraycopy(bytes, 0, out, 0, length);
		return out;
	}

	public static byte[] copy(byte[] bytes) {
		return bytes.clone();
	}

	/** First occurrence of {@code needle} in {@code haystack}, or {@code -1}. */
	public static int find(byte[] haystack, byte[] needle) {
		if (needle.length == 0) return 0;
		outer:
		for (int i = 0; i + needle.length <= haystack.length; i++) {
			for (int j = 0; j < needle.length; j++) {
				if (haystack[i + j] != needle[j]) continue outer;
			}
			return i;
		}
		return -1;
	}

	/** First occurrence at or after {@code from}. */
	public static int find(byte[] haystack, byte[] needle, int from) {
		if (needle.length == 0) return Math.max(0, from);
		if (from < 0) from = 0;
		outer:
		for (int i = from; i + needle.length <= haystack.length; i++) {
			for (int j = 0; j < needle.length; j++) {
				if (haystack[i + j] != needle[j]) continue outer;
			}
			return i;
		}
		return -1;
	}

	/** Replace the first occurrence of {@code needle}; returns a copy. */
	public static byte[] replaceFirst(byte[] bytes, byte[] needle, byte[] replacement) {
		if (needle.length != replacement.length) {
			throw new IllegalArgumentException("replaceFirst needs equal lengths (pool offsets must not move)");
		}
		int at = find(bytes, needle);
		if (at < 0) throw new IllegalArgumentException("pattern not found: " + new String(needle, StandardCharsets.ISO_8859_1));
		byte[] out = bytes.clone();
		System.arraycopy(replacement, 0, out, at, replacement.length);
		return out;
	}

	public static boolean startsWith(byte[] bytes, byte[] prefix) {
		if (bytes.length < prefix.length) return false;
		for (int i = 0; i < prefix.length; i++) {
			if (bytes[i] != prefix[i]) return false;
		}
		return true;
	}

	/** Minimal JSON string escaping (corpus manifest is written by hand, no JSON library on purpose). */
	public static String jsonEscape(String value) {
		StringBuilder sb = new StringBuilder(value.length() + 8);
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			switch (c) {
				case '"': sb.append("\\\""); break;
				case '\\': sb.append("\\\\"); break;
				case '\n': sb.append("\\n"); break;
				case '\r': sb.append("\\r"); break;
				case '\t': sb.append("\\t"); break;
				default:
					if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
					else sb.append(c);
			}
		}
		return sb.toString();
	}

	private static void requireRange(byte[] bytes, int offset, int length) {
		if (offset < 0 || length < 0 || offset + length > bytes.length) {
			throw new IllegalArgumentException("read of " + length + " byte(s) at " + offset
				+ " is outside a " + bytes.length + "-byte buffer");
		}
	}
}
