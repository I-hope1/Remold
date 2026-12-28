package remold.uihook;

import arc.scene.ui.layout.Table;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Regression tests for {@link ArcReflectionAdapter#recalculateColumns(Table)}.
 */
@DisplayName("ArcReflectionAdapter Column Recalculation")
public class ArcReflectionAdapterTest {

	private static int readTableColumns(Table table) throws Exception {
		Field f = Table.class.getDeclaredField("columns");
		f.setAccessible(true);
		return f.getInt(table);
	}

	@Test
	@DisplayName("counts endRow cells in their own row instead of shifting across row boundaries")
	public void testRecalculateColumnsRowBoundaries() throws Exception {
		// Single row of 3 cells terminated by row()
		Table singleRow = new Table();
		singleRow.add();
		singleRow.add();
		singleRow.add();
		singleRow.row();
		ArcReflectionAdapter.setTableDimensions(singleRow, 0, 0);
		ArcReflectionAdapter.recalculateColumns(singleRow);
		assertEquals(3, readTableColumns(singleRow), "3-cell row ended by row() must count all 3 columns");

		// Two single-column rows (c0 has endRow=true, c1 has endRow=false)
		Table twoSingleColRows = new Table();
		twoSingleColRows.add();
		twoSingleColRows.row();
		twoSingleColRows.add();
		ArcReflectionAdapter.setTableDimensions(twoSingleColRows, 0, 0);
		ArcReflectionAdapter.recalculateColumns(twoSingleColRows);
		assertEquals(1, readTableColumns(twoSingleColRows), "two 1-column rows must not be merged into 2 columns");
	}

	@Test
	@DisplayName("respects colspan across multiple rows and handles empty tables")
	public void testRecalculateColumnsWithColspanAndEmpty() throws Exception {
		Table mixed = new Table();
		mixed.add().colspan(2);
		mixed.add();
		mixed.row();
		mixed.add().colspan(4);
		ArcReflectionAdapter.setTableDimensions(mixed, 0, 0);
		ArcReflectionAdapter.recalculateColumns(mixed);
		assertEquals(4, readTableColumns(mixed), "max column width must account for colspan in trailing row");

		Table empty = new Table();
		ArcReflectionAdapter.setTableDimensions(empty, 0, 5);
		ArcReflectionAdapter.recalculateColumns(empty);
		assertEquals(0, readTableColumns(empty), "empty table must recalculate to 0 columns");
	}
}
