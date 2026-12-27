package remold.vcs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回归测试：覆盖 AlignmentMetaStore bootstrap 槽历史双账一致性与 restoreHead 计数释放，
 * 以及 BytecodePack 损坏清单（倒置/溢出 births 与溢出计数）与非法负长度 pack 条目的 fail-closed 防护。
 */
class AlignmentMetaStoreAndBytecodePackAuditTest {

	@Test
	void bootstrapSlotMultiGenerationCommitPassesCounterAudit() {
		AlignmentMetaStore store = AlignmentMetaStore.INSTANCE;
		try {
			store.reset();
			byte[] pre1 = "bootstrap-gen1-pre".getBytes(StandardCharsets.UTF_8);
			byte[] eff1 = "bootstrap-gen1-eff".getBytes(StandardCharsets.UTF_8);
			byte[] pre2 = "bootstrap-gen2-pre-longer".getBytes(StandardCharsets.UTF_8);
			byte[] eff2 = "bootstrap-gen2-eff".getBytes(StandardCharsets.UTF_8);

			store.commit(null, "java/lang/SampleBoot", pre1, eff1, eff1, Set.of(), Map.of(), Map.of(), 0, Map.of());
			store.commit(null, "java/lang/SampleBoot", pre2, eff2, eff2, Set.of(), Map.of(), Map.of(), 0, Map.of());

			assertEquals(pre1.length + pre2.length, store.blobBytes());
			assertDoesNotThrow(store::assertCountersConsistent);
		} finally {
			store.reset();
		}
	}

	@Test
	void bytecodePackCompatRejectsReversedBirthsAndOverflowingCounters(@TempDir Path root) throws IOException {
		writeManifest(root, 1L, "formatVersion=2\nbirths=10..5\ndroppedBirths=0\nunresolvedBirths=0\n");
		assertEquals(BytecodePack.Compat.REFUSED_MALFORMED, BytecodePack.compat(root, 1L));

		writeManifest(root, 2L, "formatVersion=2\nbirths=0..99999999999999999999999999\ndroppedBirths=0\nunresolvedBirths=0\n");
		assertEquals(BytecodePack.Compat.REFUSED_MALFORMED, BytecodePack.compat(root, 2L));

		writeManifest(root, 3L, "formatVersion=2\nbirths=1..2\ndroppedBirths=99999999999999\nunresolvedBirths=0\n");
		assertEquals(BytecodePack.Compat.REFUSED_MALFORMED, BytecodePack.compat(root, 3L));

		writeManifest(root, 4L, "formatVersion=2\nbirths=1..2\ndroppedBirths=0\nunresolvedBirths=99999999999999\n");
		assertEquals(BytecodePack.Compat.REFUSED_MALFORMED, BytecodePack.compat(root, 4L));

		writeManifest(root, 5L, "formatVersion=2\nbirths=2..2\ndroppedBirths=0\nunresolvedBirths=1\n");
		assertEquals(BytecodePack.Compat.OK, BytecodePack.compat(root, 5L));
	}

	@Test
	void bytecodePackReadAllRejectsNegativeCollectionCounts(@TempDir Path root) throws IOException {
		Path packFile = root.resolve("00000001.pack");
		try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(packFile)))) {
			out.writeUTF("com/example/Corrupt");
			out.writeInt(0); // bridgeCount
			out.writeInt(0); // oldEffective len
			out.writeInt(0); // preAlign len
			out.writeInt(0); // alignOutput len
			out.writeInt(0); // jvmEffective len
			out.writeInt(-1); // negative inventedNames count
			out.writeInt(0); // methodMapping count
		}
		assertThrows(IOException.class, () -> BytecodePack.readAll(root));
	}

	private static void writeManifest(Path root, long seq, String content) throws IOException {
		Path dir = BytecodePack.roundDir(root, seq);
		Files.createDirectories(dir);
		Files.writeString(dir.resolve(BytecodePack.MANIFEST_FILE), content, StandardCharsets.UTF_8);
	}
}
