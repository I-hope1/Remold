package remold;

import org.junit.jupiter.api.Test;
import remold.AnonClassAligner.AlignmentRejectedException;

import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Negative-fixture regression tests for the {@code maxLevel > 4} anonymous-class nesting depth gate
 * in {@link AnonClassAligner} ({@code docs/topology/04-tiers-and-rejection.md} §4.1).
 */
class AnonNestingDepthStrictGateTest {

	private static final String HOST_DOT = "test.depth.DeepHost";
	private static final String HOST_SLASH = "test/depth/DeepHost";

	@Test
	void depthFiveThrowsAlignmentRejectedExceptionInStrictMode() {
		Map<String, byte[]> compiled = compile(HOST_DOT, nestedSource(5));
		byte[] host = compiled.get(HOST_DOT);
		Map<String, byte[]> anons = anonClasses(compiled);
		boolean prev = RemoldAgent.ANON_STRICT;
		RemoldAgent.ANON_STRICT = true;
		try {
			AlignmentRejectedException ex = assertThrows(
			 AlignmentRejectedException.class,
			 () -> AnonClassAligner.align(HOST_SLASH, host, anons, anons));
			assertTrue(ex.getMessage().contains("5 > 4"), "Expected depth 5 > 4 in message: " + ex.getMessage());
			assertTrue(ex.getMessage().toLowerCase(Locale.ROOT).contains("strict"),
			 "Expected strict in message: " + ex.getMessage());
		} finally {
			RemoldAgent.ANON_STRICT = prev;
		}
	}

	@Test
	void depthFiveSucceedsInNonStrictMode() {
		Map<String, byte[]> compiled = compile(HOST_DOT, nestedSource(5));
		byte[] host = compiled.get(HOST_DOT);
		Map<String, byte[]> anons = anonClasses(compiled);
		boolean prev = RemoldAgent.ANON_STRICT;
		RemoldAgent.ANON_STRICT = false;
		try {
			AnonClassAligner.Result res = AnonClassAligner.align(HOST_SLASH, host, anons, anons);
			assertNotNull(res);
		} finally {
			RemoldAgent.ANON_STRICT = prev;
		}
	}

	@Test
	void depthFourSucceedsInStrictMode() {
		Map<String, byte[]> compiled = compile(HOST_DOT, nestedSource(4));
		byte[] host = compiled.get(HOST_DOT);
		Map<String, byte[]> anons = anonClasses(compiled);
		boolean prev = RemoldAgent.ANON_STRICT;
		RemoldAgent.ANON_STRICT = true;
		try {
			AnonClassAligner.Result res = AnonClassAligner.align(HOST_SLASH, host, anons, anons);
			assertNotNull(res);
		} finally {
			RemoldAgent.ANON_STRICT = prev;
		}
	}

	private static String nestedSource(int depth) {
		StringBuilder sb = new StringBuilder();
		sb.append("package test.depth;\n");
		sb.append("public class DeepHost {\n");
		sb.append("  public Runnable build() {\n");
		for (int i = 0; i < depth; i++) {
			sb.append("    ".repeat(i + 2)).append(i == 0 ? "return " : "new ");
			if (i == 0) sb.append("new ");
			sb.append("Runnable() { public void run() {\n");
		}
		sb.append("    ".repeat(depth + 2)).append("System.nanoTime();\n");
		for (int i = depth - 1; i >= 0; i--) {
			sb.append("    ".repeat(i + 2)).append(i == 0 ? "}};\n" : "}}.run();\n");
		}
		sb.append("  }\n}\n");
		return sb.toString();
	}

	private static Map<String, byte[]> anonClasses(Map<String, byte[]> compiled) {
		Map<String, byte[]> out = new LinkedHashMap<>();
		for (Map.Entry<String, byte[]> e : compiled.entrySet()) {
			if (!HOST_DOT.equals(e.getKey())) {
				out.put(e.getKey().replace('.', '/'), e.getValue());
			}
		}
		return out;
	}

	private static Map<String, byte[]> compile(String className, String source) {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
		StandardJavaFileManager std = compiler.getStandardFileManager(diags, Locale.ROOT, StandardCharsets.UTF_8);
		Map<String, ByteArrayOutputStream> out = new LinkedHashMap<>();
		JavaFileManager fm = new ForwardingJavaFileManager<>(std) {
			@Override
			public JavaFileObject getJavaFileForOutput(
			 Location location, String name, JavaFileObject.Kind kind, FileObject sibling) {
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				out.put(name, baos);
				return new SimpleJavaFileObject(
				 URI.create("mem:///" + name.replace('.', '/') + kind.extension), kind) {
					@Override public OutputStream openOutputStream() { return baos; }
				};
			}
		};
		JavaFileObject unit = new SimpleJavaFileObject(
		 URI.create("string:///" + className.replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE) {
			@Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return source; }
		};
		Boolean ok = compiler.getTask(
		 null, fm, diags, List.of("-g", "-proc:none"), null, Collections.singletonList(unit)).call();
		try { fm.close(); } catch (IOException ignored) { }
		assertTrue(Boolean.TRUE.equals(ok), "Compile failed: " + diags.getDiagnostics());
		Map<String, byte[]> res = new LinkedHashMap<>();
		for (Map.Entry<String, ByteArrayOutputStream> e : out.entrySet()) {
			res.put(e.getKey(), e.getValue().toByteArray());
		}
		return res;
	}
}
