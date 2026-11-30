package remold.adversarial.reject;

import remold.adversarial.RejectBytes;
import remold.adversarial.RejectClassFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Generates the T10 malformed-input corpus from the committed victim fixtures.
 *
 * <p>Output is committed to git: {@code corpus/payloads/<id>.class} plus {@code corpus/manifest.json}
 * (reviewable record: id / category / mutation / expectation / sha256) and {@code corpus/manifest.tsv}
 * (the machine-readable twin the probe parses, so no JSON parser is needed in a plain subprocess).</p>
 *
 * <p><b>Determinism</b>: payloads are pure functions of the fixture {@code .class} bytes (compiled by
 * {@code build.sh} with one fixed {@code javac}), so {@code --verify} can regenerate everything and
 * fail when the committed corpus drifted. Nothing here uses time, locale or randomness.</p>
 *
 * <p><b>Why patch instead of re-encode</b>: the corpus must contain inputs a class-file library would
 * refuse to <i>write</i> (illegal opcodes, out-of-range indices, lying attribute lengths). The patcher
 * works on absolute offsets located by {@link RejectClassFile}, so every mutation is expressed against
 * a structural field ("the {@code this_class} u2"), not a magic byte number.</p>
 *
 * <p>Usage: {@code CorpusGenerator --fixtures <dir> --out <dir> [--verify]}. With {@code --verify} the
 * generator exits non-zero when the on-disk corpus differs from what it would write.</p>
 */
public final class CorpusGenerator {

	/** One corpus record: an attack payload, an ingest case, or a batch (package-level) composition. */
	static final class Entry {
		final String id;
		final String category;
		final String expect;
		final String expectSource;
		final String expectReason;
		final String target;
		final String payloadFile;
		final String verifyMode;
		final String members;
		final int expectValue;
		final String mutation;
		/** Ingest only: corpus id whose payload file was tampered with after the digest was recorded. */
		String sourceId;
		byte[] bytes;

		Entry(String id, String category, String expect, String expectSource, String expectReason, String target,
		      String payloadFile, String verifyMode, String members, int expectValue, String mutation) {
			this.id = id;
			this.category = category;
			this.expect = expect;
			this.expectSource = expectSource;
			this.expectReason = expectReason;
			this.target = target;
			this.payloadFile = payloadFile;
			this.verifyMode = verifyMode;
			this.members = members;
			this.expectValue = expectValue;
			this.mutation = mutation;
		}
	}

	private final Map<String, byte[]> fixtures = new LinkedHashMap<>();
	private final List<Entry> entries = new ArrayList<>();

	public static void main(String[] args) throws Exception {
		Path fixtures = null;
		Path out = null;
		boolean verify = false;
		for (int i = 0; i < args.length; i++) {
			switch (args[i]) {
				case "--fixtures": fixtures = Paths.get(args[++i]); break;
				case "--out": out = Paths.get(args[++i]); break;
				case "--verify": verify = true; break;
				default: throw new IllegalArgumentException("unknown argument: " + args[i]);
			}
		}
		if (fixtures == null || out == null) {
			System.err.println("usage: CorpusGenerator --fixtures <dir> --out <dir> [--verify]");
			System.exit(2);
		}
		CorpusGenerator generator = new CorpusGenerator();
		generator.loadFixtures(fixtures);
		generator.buildEntries();
		Map<String, byte[]> files = generator.render();
		if (verify) {
			int drift = generator.verify(out, files);
			if (drift != 0) {
				System.err.println("corpus drift: " + drift + " file(s) differ from the committed corpus;"
					+ " rerun without --verify to regenerate and review the diff");
				System.exit(1);
			}
			System.out.println("corpus verify OK: " + files.size() + " file(s), " + generator.entries.size() + " entries");
			return;
		}
		generator.write(out, files);
		System.out.println("corpus written: " + files.size() + " file(s), " + generator.entries.size() + " entries -> " + out);
	}

	// ------------------------------------------------------------------ fixtures

	private void loadFixtures(Path fixtures) throws IOException {
		load("v1", fixtures.resolve("v1/probe/victim/Victim.class"));
		load("v2", fixtures.resolve("v2/probe/victim/Victim.class"));
		load("v3", fixtures.resolve("v3/probe/victim/Victim.class"));
		load("peer1", fixtures.resolve("v1/probe/victim/Peer.class"));
		load("peer2", fixtures.resolve("v2/probe/victim/Peer.class"));
	}

	private void load(String key, Path path) throws IOException {
		if (!Files.isRegularFile(path)) {
			throw new IllegalStateException("missing fixture " + path + " (run build.sh first)");
		}
		fixtures.put(key, Files.readAllBytes(path));
	}

	private byte[] fixture(String key) {
		byte[] bytes = fixtures.get(key);
		if (bytes == null) throw new IllegalStateException("unknown fixture " + key);
		return bytes;
	}

	// ------------------------------------------------------------------ corpus

	private void buildEntries() {
		byte[] v1 = fixture("v1");
		byte[] v2 = fixture("v2");
		byte[] v3 = fixture("v3");
		byte[] peer1 = fixture("peer1");
		byte[] peer2 = fixture("peer2");
		RejectClassFile scan = RejectClassFile.scan(v1);
		RejectClassFile.Member value = must(scan.method("value", "()I"), "value()I");
		RejectClassFile.Member add = must(scan.method("add", "(II)I"), "add(II)I");
		RejectClassFile.Member guarded = must(scan.method("guarded", "(I)I"), "guarded(I)I");
		RejectClassFile.Member scaled = must(scan.method("scaled", "(I)I"), "scaled(I)I");
		RejectClassFile.Member label = must(scan.method("label", "(I)Ljava/lang/String;"), "label(I)String");
		RejectClassFile.Member concat = must(scan.method("concat", "(Ljava/lang/String;)Ljava/lang/String;"), "concat");
		RejectClassFile.Member counter = must(scan.field("counter"), "field counter");
		RejectClassFile.Member marks = must(scan.field("marks"), "field marks");
		RejectClassFile.Member items = must(scan.field("items"), "field items");
		RejectClassFile.Code valueBody = must(value.code(), "value()I Code");
		RejectClassFile.Code addBody = must(add.code(), "add Code");
		RejectClassFile.Code labelBody = must(label.code(), "label Code");
		RejectClassFile.Code concatBody = must(concat.code(), "concat Code");
		RejectClassFile.Attr annotations = must(scan.classAttribute("RuntimeVisibleAnnotations"), "RuntimeVisibleAnnotations");
		RejectClassFile.Attr nestMembers = must(scan.classAttribute("NestMembers"), "NestMembers");
		RejectClassFile.Attr innerClasses = must(scan.classAttribute("InnerClasses"), "InnerClasses");
		RejectClassFile.Attr sourceFile = must(scan.classAttribute("SourceFile"), "SourceFile");
		RejectClassFile.Attr itemsSignature = must(items.attribute("Signature"), "items Signature");

		String A = "A-structure";
		String B = "B-bytecode";
		String C = "C-metadata";
		String D = "D-resource";
		String E = "E-semantic";
		String F = "F-package";
		String CTRL = "CTRL-control";
		String G = "G-jbr-crash";

		// ---- A: structural corruption of the class file itself -------------------------------
		addPayload("A01-bad-magic", A, "reject", "gate", "bad magic", "victim",
			patch(v1, b -> {
				b[0] = (byte) 0xDE; b[1] = (byte) 0xAD; b[2] = (byte) 0xBE; b[3] = (byte) 0xEF;
			}), "magic CAFEBABE -> DEADBEEF");
		addPayload("A02-short-header", A, "reject", "gate", "shorter than the 8-byte header", "victim",
			RejectBytes.truncate(v1, 6), "truncated to 6 bytes (shorter than the 8-byte header)");
		addPayload("A03-pool-count-zero", A, "reject", "gate", "constant pool count 0 is empty", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, scan.poolCountOffset, 0)),
			"constant_pool_count set to 0; the pool the header claims is empty");
		addPayload("A04-pool-truncated", A, "reject", "gate", "truncated class file", "victim",
			RejectBytes.truncate(v1, scan.poolEnd - 6),
			"cut 6 bytes before the end of the constant pool so the last Utf8/payload runs past EOF");
		addPayload("A05-this-class-out-of-range", A, "reject", "gate", "this_class index", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, scan.thisClassIndexOffset, scan.poolCount + 7)),
			"this_class points " + 7 + " entries past the end of the constant pool");
		addPayload("A06-this-class-not-class-entry", A, "reject", "gate", "CONSTANT_Class", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, scan.thisClassIndexOffset, scan.utf8Index("value"))),
			"this_class points at a CONSTANT_Utf8 slot instead of a CONSTANT_Class entry");
		addPayload("A07-truncated-after-this-class", A, "reject", "gate", "unparseable class file", "victim",
			RejectBytes.truncate(v1, scan.thisClassIndexOffset + 2),
			"constant pool and this_class are intact, everything from super_class on is missing");
		addPayload("A08-attribute-length-overflow", A, "reject", "gate", "unparseable class file", "victim",
			patch(v1, b -> RejectBytes.patchU4(b, sourceFile.lenOffset, 0x7F000000)),
			"SourceFile attribute_length lies about its payload (0x7F000000 > file)");
		addPayload("A09-attributes-count-huge", A, "reject", "gate", "unparseable class file", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, scan.attributesCountOffset, 0xFFFF)),
			"class attributes_count set to 0xFFFF: the attribute table cannot fit");

		// ---- B: constant pool is intact, the bytecode is not --------------------------------
		addPayload("B01-illegal-opcode", B, "reject", "gate", "reserved opcode 0xcb", "victim",
			patch(v1, b -> RejectBytes.patchU1(b, valueBody.codeOffset, 0xCB)),
			"value() byte 0 replaced with opcode 0xCB (outside the JVMS instruction set)");
		addPayload("B02-jump-out-of-range", B, "reject", "gate", "branch target", "victim",
			patch(v1, b -> {
				RejectBytes.patchU1(b, addBody.codeOffset, 0xA7);      // goto
				RejectBytes.patchU2(b, addBody.codeOffset + 1, 0x7FFF); // +32767, far past code_length
			}), "add(II)I starts with goto +32767, a branch target far outside the method body");
		addPayload("B03-stackmap-inconsistent", B, "reject", "gate", "StackMapTable declares", "victim",
			patch(v1, b -> RejectBytes.patchU1(b, labelBody.attribute("StackMapTable").payloadOffset, 0xFF)),
			"label(I) StackMapTable frames rewritten to full_frame where the reader expects same_frame");
		addPayload("B04-max-stack-underflow", B, "reject", "jvm", "VerifyError", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, valueBody.maxStackOffset, 0)),
			"value()I declares max_stack=0 but pushes and returns an int");
		addPayload("B05-local-index-out-of-range", B, "reject", "gate", "max_locals", "victim",
			patch(v1, b -> {
				RejectBytes.patchU1(b, addBody.codeOffset, 0x15);       // iload
				RejectBytes.patchU1(b, addBody.codeOffset + 1, 0xF0);   // local 240
			}), "add(II)I loads local 240 while max_locals is 3");
		addPayload("B06-exception-handler-out-of-range", B, "reject", "gate", "exception table range", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, labelBody.exceptionTableOffset + 2, 0x7FFF)),
			"label(I) exception_table[0].handler_pc set to 0x7FFF, past code_length");
		addPayload("B07-code-attribute-length-overflow", B, "reject", "gate", "unparseable class file", "victim",
			patch(v1, b -> RejectBytes.patchU4(b, valueBody.attr.lenOffset, 0x7FFF0000)),
			"value() Code attribute_length claims 0x7FFF0000 bytes");

		// ---- C: metadata tables (nest / annotations / bootstrap / generics) -----------------
		addPayload("C01-bad-nest-members-index", C, "reject", "gate", "unparseable class file", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, nestMembers.payloadOffset, 0xFFFF)),
			"NestMembers entry points at constant-pool index 0xFFFF");
		addPayload("C02-annotation-value-tag-tolerated", C, "accept", "-", "-", "victim",
			patch(v1, b -> RejectBytes.patchU1(b, annotations.payloadOffset + 8, 0x00)),
			"REPORT-GAP: first RuntimeVisibleAnnotations element_value tag replaced with 0x00; ASM's structural"
				+ " pass does not descend into annotation values and the JVM does not verify them", 1);
		addPayload("C03-annotation-attribute-length-overflow", C, "reject", "gate", "unparseable class file", "victim",
			patch(v1, b -> RejectBytes.patchU4(b, annotations.lenOffset, 0x00FF0000)),
			"RuntimeVisibleAnnotations attribute_length claims 0x00FF0000 bytes");
		addPayload("C04-bad-bootstrap-index", C, "reject", "jvm", "VerifyError", "victim",
			patch(v1, b -> {
				int indy = findOpcode(v1, concatBody, 0xBA);
				RejectBytes.patchU2(b, indy + 1, 0xFFFF);
			}), "concat() invokedynamic bootstrap_method_attr_index set to 0xFFFF");
		addPayload("C05-bad-signature-index", C, "reject", "gate", "unparseable class file", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, itemsSignature.payloadOffset, 0x5B30)),
			"field items Signature attribute points at constant-pool index 0x5B30 (out of the 91-entry pool)");
		addPayload("C06-bad-inner-classes-index", C, "reject", "gate", "unparseable class file", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, innerClasses.payloadOffset, 0xFFFF)),
			"InnerClasses.inner_class_info_index set to 0xFFFF");
		addPayload("C07-bad-signature-string", C, "accept", "-", "-", "victim",
			patch(v1, b -> RejectBytes.patchU1(b, scan.utf8PayloadOffsetOf("Ljava/util/List<Ljava/lang/String;>;"), '[')),
			"REPORT-GAP: field items Signature string mangled ('L' -> '['); the attribute is opaque to ASM's"
				+ " structural pass and the JVM does not verify it, so reflection on the generic type breaks", 1);

		// ---- D: declared sizes / counts far beyond the file (bounded corpus) ----------------
		addPayload("D01-huge-code-attribute", D, "reject", "gate", "unparseable class file", "victim",
			patch(v1, b -> RejectBytes.patchU4(b, labelBody.attr.lenOffset, 0x7FFFFFF0)),
			"label(I) Code attribute_length declares 0x7FFFFFF0 bytes (must be refused without allocating)");
		addPayload("D02-huge-constant-pool", D, "reject", "gate", "unknown constant pool tag", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, scan.poolCountOffset, 0xFFFF)),
			"constant_pool_count set to 0xFFFF against a 91-entry pool");
		addPayload("D03-huge-methods-count", D, "reject", "gate", "unparseable class file", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, scan.methodsCountOffset, 0xFFFF)),
			"methods_count set to 0xFFFF against 9 real method_info entries");
		addPayload("D04-huge-fields-count", D, "reject", "gate", "unparseable class file", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, scan.fieldsCountOffset, 0xFFFF)),
			"fields_count set to 0xFFFF against 4 real field_info entries");

		// ---- E: semantic anomalies the JVM checks at redefine time --------------------------
		addPayload("E01-wrong-return-type", E, "reject", "jvm", "VerifyError", "victim",
			patch(v1, b -> RejectBytes.patchU1(b, valueBody.codeOffset + 1, 0xB0)),
			"value()I ends with areturn, returning an int where a reference is required");
		addPayload("E02-duplicate-field", E, "reject", "jvm", "ClassFormatError", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, marks.nameIndexOffset, counter.nameIndex)),
			"field marks renamed to counter: two fields with the same name and descriptor");
		addPayload("E03-illegal-field-descriptor", E, "reject", "jvm", "ClassFormatError", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, marks.descIndexOffset, scan.utf8Index("pos"))),
			"field marks descriptor_index points at the Utf8 'pos' (not a field descriptor)");
		addPayload("E04-duplicate-method", E, "reject", "jvm", "ClassFormatError", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, scaled.nameIndexOffset, guarded.nameIndex)),
			"method scaled renamed to guarded: two methods with the same name and descriptor");
		addPayload("E05-descriptor-arity-mismatch", E, "reject", "jvm", "ClassFormatError", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, value.descIndexOffset, label.descIndex)),
			"value() descriptor swapped for label(I)Ljava/lang/String; while the body still returns an int");

		// ---- CTRL: negative controls (an always-reject harness must not pass this group) -----
		addPayload("CTRL-valid-v2", CTRL, "accept", "-", "-", "victim", v2,
			"unmodified v2 bytes: the same harness must accept an honest body-only redefinition", 2);
		addPayload("CTRL-noop-identical", CTRL, "accept", "-", "-", "victim", v1,
			"re-submit byte-identical v1: accepted, behaviour unchanged", 1);
		addPayload("CTRL-unrelated-sourcefile", CTRL, "accept", "-", "-", "victim",
			RejectBytes.replaceFirst(v2, RejectBytes.utf8("Victim.java"), RejectBytes.utf8("Victim.javb")),
			"v2 with the SourceFile value changed (semantically unrelated): must not be rejected", 2);
		addPayload("CTRL-name-mismatch", CTRL, "reject", "gate", "does not match the target class", "victim", peer2,
			"structurally valid Peer v2 bytes fed as a redefinition of Victim (binary name mismatch)");
		// JBR 25 实测：major=45（Java 1.1，无 StackMapTable）能过"区间判据"，但增强重定义在
		// VM_EnhancedRedefineClasses::do_topological_class_sorting 直接 SIGSEGV —— "能解析"≠"能安全热更"。
		addPayload("B08-legacy-class-major", B, "reject", "gate", "older than Java 6", "victim",
			patch(v1, b -> RejectBytes.patchU2(b, 6, 45)),
			"class file major set to 45 (Java 1.1, no StackMapTable): JBR 25 aborts on it in the enhanced path");
		addPayload("G01-truncated-one-byte", G, "reject", "gate", "shorter than the 8-byte header", "victim",
			new byte[] { 0x00 }, "one-byte payload {0x00}: the input from docs/status.md risk 13");

		// ---- F: package-level (batch) anomalies --------------------------------------------
		addBatch("F01-batch-with-malformed-member", F, "reject", "any",
			"peer:PAY-peer-v2:apply,victim:A01-bad-magic:skip",
			"batch of [Peer v2, Victim with bad magic]: the malformed member must be isolated and the"
				+ " valid member must still land");
		addBatch("F02-batch-duplicate-bad-second", F, "containment", "gate",
			"victim:CTRL-valid-v2:apply,victim:A01-bad-magic:skip",
			"same class submitted twice in one batch, second copy malformed: the good copy decides (value 2)", 2);
		addBatch("F03-batch-conflicting-duplicates", F, "deterministic", "-",
			"victim:CTRL-valid-v2:apply,victim:PAY-victim-v3:apply",
			"same class submitted twice with divergent valid bodies: outcome must be deterministic");
		addBatch("F04-batch-shuffled-order", F, "reject", "any",
			"victim:A01-bad-magic:skip,peer:PAY-peer-v2:apply",
			"F01 batch with the member order reversed (order must not change the verdicts)");
		addIngest("F05-package-digest-mismatch", F, "A01-bad-magic",
			"payload bytes do not match the manifest sha256: ingest must refuse them");
		addBatch("F06-batch-repeat-submission", F, "accept", "-",
			"victim:CTRL-valid-v2:apply",
			"the same package submitted twice in a row: second submission must not corrupt the class", 2);

		// Payloads referenced by batch entries; they are also first-class corpus entries.
		addPayload("PAY-victim-v3", F, "deterministic", "-", "-", "victim", v3,
			"unmodified v3 bytes (value()==3), used by the conflicting-duplicate batch", 3);
		addPayload("PAY-peer-v2", F, "accept", "-", "-", "peer", peer2,
			"unmodified Peer v2 bytes (value()==2), the valid companion of the batch entries", 2);
	}

	private static RejectClassFile.Member must(RejectClassFile.Member member, String what) {
		if (member == null) throw new IllegalStateException("fixture is missing " + what);
		return member;
	}

	private static RejectClassFile.Code must(RejectClassFile.Code code, String what) {
		if (code == null) throw new IllegalStateException("fixture is missing " + what);
		return code;
	}

	private static RejectClassFile.Attr must(RejectClassFile.Attr attr, String what) {
		if (attr == null) throw new IllegalStateException("fixture is missing " + what);
		return attr;
	}

	private interface Patch {
		void apply(byte[] bytes);
	}

	private byte[] patch(byte[] base, Patch patch) {
		byte[] copy = base.clone();
		patch.apply(copy);
		return copy;
	}

	/** Mangles every {@code Signature} payload of the class so reflection on the fixture breaks. */
	private byte[] patchSignatures(byte[] base, RejectClassFile.Attr signature) {
		byte[] copy = base.clone();
		RejectBytes.patchU1(copy, signature.payloadOffset, '[');
		return copy;
	}

	/** First {@code opcode} byte inside {@code code}, as an absolute file offset. */
	private static int findOpcode(byte[] bytes, RejectClassFile.Code code, int opcode) {
		for (int i = 0; i < code.codeLength; i++) {
			if ((bytes[code.codeOffset + i] & 0xFF) == opcode) return code.codeOffset + i;
		}
		throw new IllegalStateException("opcode " + opcode + " not found in the fixture method body");
	}

	private void addPayload(String id, String category, String expect, String expectSource, String expectReason,
	                        String target, byte[] bytes, String mutation) {
		addPayload(id, category, expect, expectSource, expectReason, target, bytes, mutation, -1);
	}

	private void addPayload(String id, String category, String expect, String expectSource, String expectReason,
	                        String target, byte[] bytes, String mutation, int expectValue) {
		Entry entry = new Entry(id, category, expect, expectSource, expectReason, target,
			"payloads/" + id + ".class", "observed", "-", expectValue, mutation);
		entry.bytes = bytes;
		entries.add(entry);
	}

	private void addBatch(String id, String category, String expect, String source, String members, String mutation) {
		addBatch(id, category, expect, source, members, mutation, -1);
	}

	private void addBatch(String id, String category, String expect, String source, String members, String mutation,
	                      int expectValue) {
		entries.add(new Entry(id, category, expect, source, "-", "-", "-", "observed", members, expectValue, mutation));
	}

	private void addIngest(String id, String category, String sourceId, String mutation) {
		Entry entry = new Entry(id, category, "reject", "ingest", "-", "victim", "-", "tampered",
			"victim:" + sourceId + ":skip", -1, mutation);
		entry.sourceId = sourceId;
		entries.add(entry);
	}

	// ------------------------------------------------------------------ rendering

	/** Every file the corpus consists of: payloads + manifest.json + manifest.tsv. */
	private Map<String, byte[]> render() {
		Map<String, byte[]> files = new LinkedHashMap<>();
		for (Entry entry : entries) {
			if (entry.bytes != null) files.put(entry.payloadFile, entry.bytes);
		}
		// Ingest case: the on-disk payload is deliberately tampered after the digest was recorded.
		for (Entry entry : entries) {
			if ("tampered".equals(entry.verifyMode)) {
				Entry source = byId(entry.sourceId);
				byte[] tampered = files.get(source.payloadFile).clone();
				tampered[tampered.length - 1] ^= 0x01;
				files.put(entry.id + ".tampered.class", tampered);
			}
		}
		files.put("manifest.json", renderJson().getBytes(StandardCharsets.UTF_8));
		files.put("manifest.tsv", renderTsv().getBytes(StandardCharsets.UTF_8));
		return files;
	}

	private Entry byId(String id) {
		for (Entry entry : entries) {
			if (entry.id.equals(id)) return entry;
		}
		throw new IllegalStateException("unknown corpus id: " + id);
	}

	private String renderTsv() {
		StringBuilder sb = new StringBuilder();
		sb.append("id\tcategory\texpect\texpectSource\texpectReason\ttarget\tpayload\tverify\tmembers\texpectValue\tmutation\n");
		for (Entry entry : entries) {
			String payload = entry.payloadFile;
			if ("tampered".equals(entry.verifyMode)) payload = entry.id + ".tampered.class";
			sb.append(entry.id).append('\t')
				.append(entry.category).append('\t')
				.append(entry.expect).append('\t')
				.append(entry.expectSource).append('\t')
				.append(entry.expectReason).append('\t')
				.append(entry.target).append('\t')
				.append(payload).append('\t')
				.append(entry.verifyMode).append('\t')
				.append(entry.members).append('\t')
				.append(entry.expectValue).append('\t')
				.append(entry.mutation.replace('\t', ' ').replace('\n', ' ')).append('\n');
		}
		return sb.toString();
	}

	private String renderJson() {
		StringBuilder sb = new StringBuilder();
		sb.append("{\n");
		sb.append("  \"schema\": \"remold-reject-corpus/1\",\n");
		sb.append("  \"seed\": 20261129,\n");
		sb.append("  \"fixtureMajor\": ").append(RejectClassFile.scan(fixture("v1")).major).append(",\n");
		sb.append("  \"note\": \"T10 malformed class/package inputs. Generated by CorpusGenerator; do not edit by hand.\",\n");
		sb.append("  \"entries\": [\n");
		for (int i = 0; i < entries.size(); i++) {
			Entry entry = entries.get(i);
			String payload = entry.payloadFile;
			byte[] bytes = entry.bytes;
			if ("tampered".equals(entry.verifyMode)) {
				payload = entry.id + ".tampered.class";
				bytes = null; // digest is rendered from the generated file below
			}
			sb.append("    {\n");
			sb.append("      \"id\": \"").append(RejectBytes.jsonEscape(entry.id)).append("\",\n");
			sb.append("      \"category\": \"").append(RejectBytes.jsonEscape(entry.category)).append("\",\n");
			sb.append("      \"expect\": \"").append(RejectBytes.jsonEscape(entry.expect)).append("\",\n");
			sb.append("      \"expectSource\": \"").append(RejectBytes.jsonEscape(entry.expectSource)).append("\",\n");
			sb.append("      \"expectReason\": \"").append(RejectBytes.jsonEscape(entry.expectReason)).append("\",\n");
			sb.append("      \"target\": \"").append(RejectBytes.jsonEscape(entry.target)).append("\",\n");
			sb.append("      \"payload\": \"").append(RejectBytes.jsonEscape(payload)).append("\",\n");
			if (entry.expectValue >= 0) {
				sb.append("      \"expectValue\": ").append(entry.expectValue).append(",\n");
			}
			if (!"-".equals(entry.members)) {
				sb.append("      \"members\": \"").append(RejectBytes.jsonEscape(entry.members)).append("\",\n");
			}
			sb.append("      \"mutation\": \"").append(RejectBytes.jsonEscape(entry.mutation)).append("\",\n");
			String digest = "-";
			if (bytes != null) {
				digest = RejectBytes.sha256Hex(bytes);
			} else if ("tampered".equals(entry.verifyMode)) {
				// The recorded digest is the one of the *original* payload: the tampered copy on disk is
				// what a corrupted package would deliver, and ingest must refuse it.
				digest = RejectBytes.sha256Hex(byId(entry.sourceId).bytes);
			}
			sb.append("      \"sha256\": \"").append(digest).append("\"\n");
			sb.append("    }").append(i + 1 < entries.size() ? "," : "").append("\n");
		}
		sb.append("  ]\n");
		sb.append("}\n");
		return sb.toString();
	}

	private byte[] fixtureDigestSource(Entry source) {
		byte[] base = source.bytes.clone();
		base[base.length - 1] ^= 0x01;
		return base;
	}

	// ------------------------------------------------------------------ io

	private void write(Path out, Map<String, byte[]> files) throws IOException {
		Path payloads = out.resolve("payloads");
		Files.createDirectories(payloads);
		for (Map.Entry<String, byte[]> file : files.entrySet()) {
			Path target = out.resolve(file.getKey());
			Files.createDirectories(target.getParent());
			Files.write(target, file.getValue());
		}
		// Remove payloads that no longer correspond to an entry (renamed/removed corpus items).
		List<Path> stale = new ArrayList<>();
		try (var stream = Files.list(payloads)) {
			stream.filter(p -> p.getFileName().toString().endsWith(".class")).forEach(p -> {
				String name = "payloads/" + p.getFileName();
				if (!files.containsKey(name)) stale.add(p);
			});
		}
		for (Path p : stale) Files.delete(p);
	}

	private int verify(Path out, Map<String, byte[]> files) throws IOException {
		int drift = 0;
		List<String> names = new ArrayList<>(files.keySet());
		names.sort(Comparator.naturalOrder());
		for (String name : names) {
			Path target = out.resolve(name);
			if (!Files.isRegularFile(target)) {
				System.err.println("corpus drift: missing " + name);
				drift++;
				continue;
			}
			byte[] onDisk = Files.readAllBytes(target);
			if (!java.util.Arrays.equals(onDisk, files.get(name))) {
				System.err.println("corpus drift: " + name + " differs (disk sha256 "
					+ RejectBytes.sha256Hex(onDisk) + ", generated " + RejectBytes.sha256Hex(files.get(name)) + ")");
				drift++;
			}
		}
		Path payloads = out.resolve("payloads");
		if (Files.isDirectory(payloads)) {
			try (var stream = Files.list(payloads)) {
				for (Path p : (Iterable<Path>) stream::iterator) {
					String name = "payloads/" + p.getFileName();
					if (!files.containsKey(name)) {
						System.err.println("corpus drift: stale " + name);
						drift++;
					}
				}
			}
		}
		return drift;
	}
}
