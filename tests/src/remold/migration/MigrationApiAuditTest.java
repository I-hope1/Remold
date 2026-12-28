package remold.migration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for {@code api} module audit findings in {@link MigrationResult}
 * and {@link MigrationReport}.
 */
class MigrationApiAuditTest {

	@Test
	void migrationResultEqualsComparesValuesAndKindsNotJustFieldNames() {
		MigrationResult a = MigrationResult.builder()
			.setInt("score", 10)
			.setRef("label", "alpha")
			.build();
		MigrationResult same = MigrationResult.builder()
			.setInt("score", 10)
			.setRef("label", "alpha")
			.build();
		MigrationResult differentInt = MigrationResult.builder()
			.setInt("score", 20)
			.setRef("label", "alpha")
			.build();
		MigrationResult differentKind = MigrationResult.builder()
			.setLong("score", 10L)
			.setRef("label", "alpha")
			.build();
		MigrationResult differentRef = MigrationResult.builder()
			.setInt("score", 10)
			.setRef("label", "beta")
			.build();
		MigrationResult nullRef = MigrationResult.builder()
			.setInt("score", 10)
			.setRef("label", null)
			.build();

		assertEquals(a, same);
		assertEquals(a.hashCode(), same.hashCode());
		assertNotEquals(a, differentInt);
		assertNotEquals(a, differentKind);
		assertNotEquals(a, differentRef);
		assertNotEquals(a, nullRef);
	}

	@Test
	void migrationResultDistinguishesSignedZeroRawBits() {
		MigrationResult posZero = MigrationResult.builder()
			.setDouble("ratio", 0.0d)
			.build();
		MigrationResult negZero = MigrationResult.builder()
			.setDouble("ratio", -0.0d)
			.build();

		assertNotEquals(posZero, negZero);
		assertNotEquals(posZero.writes().get("ratio"), negZero.writes().get("ratio"));
	}

	@Test
	void fieldWriteEqualsAndHashCodeRespectAllFields() {
		MigrationResult.FieldWrite w1 = MigrationResult.builder().setBoolean("flag", true).build().writes().get("flag");
		MigrationResult.FieldWrite w2 = MigrationResult.builder().setBoolean("flag", true).build().writes().get("flag");
		MigrationResult.FieldWrite w3 = MigrationResult.builder().setBoolean("flag", false).build().writes().get("flag");
		MigrationResult.FieldWrite w4 = MigrationResult.builder().setByte("flag", (byte) 1).build().writes().get("flag");

		assertEquals(w1, w2);
		assertEquals(w1.hashCode(), w2.hashCode());
		assertNotEquals(w1, w3);
		assertNotEquals(w1, w4);
	}

	@Test
	void migrationReportBuilderRejectsNullStatusUpfront() {
		NullPointerException ex = assertThrows(
			NullPointerException.class,
			() -> MigrationReport.builder("com.example.Demo", null)
		);
		assertTrue(ex.getMessage().contains("status"));
	}
}
