package app;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.TimeZone;
import java.util.function.IntFunction;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.postgresql.core.BaseConnection;
import org.postgresql.core.BaseStatement;
import org.postgresql.core.Encoding;
import org.postgresql.core.Field;
import org.postgresql.core.Oid;
import org.postgresql.core.Query;
import org.postgresql.core.QueryExecutor;
import org.postgresql.core.ResultCursor;
import org.postgresql.core.Tuple;
import org.postgresql.jdbc.FieldMetadata;
import org.postgresql.jdbc.PgResultSet;
import org.postgresql.jdbc.TypeInfoCache;
import org.postgresql.util.LruCache;
import org.w3c.dom.Element;

@Isolated("Changes the JVM default time zone in the pgjdbc test")
class QueryExportWriterTest {
	private static final String UNICODE = "\u00e9 \ud83d\ude80";
	private static final String CONTROLS = " \t\r\n\0\u0001 " + UNICODE;
	private static final String[] LABELS = { "dup", "dup", "quoted\" & <" + UNICODE, "binary", "missing", "empty" };
	private static final Object[] VALUES = { new BigDecimal("1234567890123456789.125"), "=42+1", CONTROLS, new byte[] {0, -1}, null, "" };

	@Test
	void jsonKeepsPositionalValuesIncludingDuplicateLabelsAndPrecision() throws Exception {
		var output = export("json", LABELS, VALUES);
		var json = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(output);
		assertEquals("dup", json.at("/columns/0").textValue());
		assertEquals("dup", json.at("/columns/1").textValue());
		assertEquals(LABELS[2], json.at("/columns/2").textValue());
		assertEquals(VALUES[0], json.at("/rows/0/0").decimalValue());
		assertEquals(VALUES[1], json.at("/rows/0/1").textValue());
		assertEquals(CONTROLS, json.at("/rows/0/2").textValue());
		assertArrayEquals((byte[]) VALUES[3], json.at("/rows/0/3").binaryValue());
		assertTrue(json.at("/rows/0/4").isNull());
		assertEquals("", json.at("/rows/0/5").textValue());
	}

	@Test
	void csvUsesCrLfAndPreservesQuotedFieldsAndNullLexically() throws Exception {
		var bytes = export("CSV", new String[] {"a", "a", "a,\"\r\n"}, new Object[] {null, "", "x,\"\r\n" + UNICODE});
		assertEquals("\"a\",\"a\",\"a,\"\"\r\n\"\r\n,\"\",\"x,\"\"\r\n" + UNICODE + "\"\r\n", utf8(bytes));
	}

	@Test
	void xmlPreservesDuplicateLabelsControlCharactersAndNull() throws Exception {
		var doc = xml(export("xml", LABELS, VALUES));
		var columns = doc.getElementsByTagName("column");
		var values = doc.getElementsByTagName("value");
		assertEquals("dup", columns.item(0).getTextContent());
		assertEquals("dup", columns.item(1).getTextContent());
		assertEquals(LABELS[2], columns.item(2).getTextContent());
		var controls = (Element) values.item(2);
		assertEquals("number", ((Element) values.item(0)).getAttribute("type"));
		assertEquals("base64-utf8", controls.getAttribute("encoding"));
		assertEquals(CONTROLS, utf8(Base64.getDecoder().decode(controls.getTextContent())));
		assertEquals("base64", ((Element) values.item(3)).getAttribute("encoding"));
		assertEquals("true", ((Element) values.item(4)).getAttribute("null"));
		assertFalse(((Element) values.item(5)).hasAttribute("null"));
		var cr = xml(export("xml", new String[] {"\r\n"}, new Object[] {"\r\n"}));
		assertEquals("\r\n", cr.getElementsByTagName("column").item(0).getTextContent());
		assertEquals("\r\n", cr.getElementsByTagName("value").item(0).getTextContent());
	}

	@Test
	void sqlQuotesNamesAndValuesAndRejectsUnsupportedData() throws Exception {
		var bytes = export("sql", new String[] {"a\"b", "date", "number", "bool", "null", "blob"},
			new Object[] {"O'Brien\r\n" + UNICODE, java.sql.Date.valueOf("2026-03-09"), new BigDecimal("1.2300"), true, null, new byte[] {0, -1}});
		assertEquals("INSERT INTO \"t\"\".name\" (\"a\"\"b\", \"date\", \"number\", \"bool\", \"null\", \"blob\") VALUES ('O''Brien\r\n"
			+ UNICODE + "', '2026-03-09', 1.2300, TRUE, NULL, X'00ff');\n", utf8(bytes));
		assertThrows(IOException.class, () -> export("sql", LABELS, VALUES));
		assertThrows(IOException.class, () -> export("sql", new String[] {"a"}, new Object[] {"\0"}));
	}

	@Test
	void xlsxUsesInlineStringsAndEnforcesItsBoundaries() throws Exception {
		String[] labels = {"duplicate", "duplicate", "control", "decimal", "bool", "missing", "empty", "literal"};
		byte[] workbook = export("xlsx", labels, new Object[] {"=1+2", 42, CONTROLS, VALUES[0], true, null, "", "_x0001_"});
		var entries = new ArrayList<String>();
		try (var zip = new ZipInputStream(new ByteArrayInputStream(workbook))) {
			for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
				entries.add(entry.getName());
				var document = xml(zip.readAllBytes());
				if (!entry.getName().endsWith("sheet1.xml")) continue;
				assertEquals(0, document.getElementsByTagName("f").getLength());
				var cells = document.getElementsByTagName("c");
				assertEquals("A2", ((Element) cells.item(8)).getAttribute("r"));
				assertEquals("inlineStr", ((Element) cells.item(8)).getAttribute("t"));
				assertEquals("n", ((Element) cells.item(9)).getAttribute("t"));
				assertEquals(" \t_x000D_\n_x0000__x0001_ " + UNICODE, cells.item(10).getTextContent());
				assertEquals(VALUES[0].toString(), cells.item(11).getTextContent());
				assertEquals("b", ((Element) cells.item(12)).getAttribute("t"));
				assertFalse(((Element) cells.item(13)).hasAttribute("t"));
				assertEquals("_x005F_x0001_", cells.item(15).getTextContent());
			}
		}
		assertEquals(List.of("[Content_Types].xml", "_rels/.rels", "xl/_rels/workbook.xml.rels", "xl/workbook.xml", "xl/worksheets/sheet1.xml"), entries);
		if ("1".equals(System.getenv("MCP_SQL_TEST_OPENPYXL"))) {
			var checker = new ProcessBuilder("python3", "-c", """
				import io, sys, openpyxl
				w = openpyxl.load_workbook(io.BytesIO(sys.stdin.buffer.read()), data_only=False)
				s = w['Results']
				assert s['A1'].value == s['B1'].value == 'duplicate'
				assert s['A2'].data_type == 's' and s['A2'].value == '=1+2'
				assert s['B2'].value == 42 and s['E2'].value is True
				assert s['D2'].value == '1234567890123456789.125' and s['F2'].value is None and s['G2'].value == ''
				""").inheritIO().redirectInput(ProcessBuilder.Redirect.PIPE).start();
			try (var input = checker.getOutputStream()) { input.write(workbook); }
			assertEquals(0, checker.waitFor());
		}
		assertDoesNotThrow(() -> export("xlsx", new String[] {"x"}, new Object[] {"x".repeat(32_767)}));
		assertThrows(IOException.class, () -> export("xlsx", new String[] {"x"}, new Object[] {"x".repeat(32_768)}));
		assertThrows(IOException.class, () -> export("xlsx", new String[16_385], new Object[0]));
		var xlsx = new ByteArrayOutputStream();
		var lastColumn = new String[16_384];
		java.util.Arrays.fill(lastColumn, "x");
		QueryExportWriter.write("xlsx", xlsx, new Cursor(lastColumn, 0, row -> null).result, null, null);
		try (var zip = new ZipInputStream(new ByteArrayInputStream(xlsx.toByteArray()))) {
			for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
				if (entry.getName().endsWith("sheet1.xml")) assertTrue(utf8(zip.readAllBytes()).contains("r=\"XFD1\""));
			}
		}
	}

	@Test
	void streamsWithOneLookaheadAndLeavesResourcesOpen() throws Exception {
		for (String format : List.of("csv", "json", "xml", "sql", "xlsx")) {
			var output = new ByteArrayOutputStream() {
				@Override public void close() { fail("writer closed caller output"); }
			};
			var cursor = new Cursor(new String[] {"label"}, 3, index -> new Object[] {index});
			assertEquals(new QueryExportWriter.Summary(2, true), QueryExportWriter.write(format, output, cursor.result, 2, "t"));
			assertEquals(3, cursor.nextCalls);
			assertEquals(2, cursor.cells);
			var exact = new Cursor(new String[] {"label"}, 2, index -> new Object[] {index});
			assertEquals(new QueryExportWriter.Summary(2, false), QueryExportWriter.write(format, output, exact.result, 2, "t"));
			assertEquals(3, exact.nextCalls);
			var empty = new Cursor(new String[] {"label"}, 0, index -> fail("no values expected"));
			assertEquals(new QueryExportWriter.Summary(0, false), QueryExportWriter.write(format, output, empty.result, null, "t"));
			assertEquals(1, empty.nextCalls);
			var zero = new Cursor(new String[] {"label"}, 1, index -> fail("no values expected"));
			assertEquals(new QueryExportWriter.Summary(0, true), QueryExportWriter.write(format, output, zero.result, 0, "t"));
		}
		var output = new ByteArrayOutputStream();
		var cursor = new Cursor(new String[] {"label"}, 250, index -> {
			if (index == 200) assertTrue(output.size() > 0);
			return new Object[] {"streaming data".repeat(50)};
		});
		assertEquals(new QueryExportWriter.Summary(250, false), QueryExportWriter.write("json", output, cursor.result, null, null));
		var rows = new Cursor(new String[0], 1_048_576, index -> fail("no values expected"));
		assertThrows(IOException.class, () -> QueryExportWriter.write("xlsx", OutputStream.nullOutputStream(), rows.result, null, null));
		assertEquals(1_048_576, rows.nextCalls);
		var invalid = new Cursor(new String[0], 0, index -> fail("no values expected"));
		assertThrows(IllegalArgumentException.class, () -> QueryExportWriter.write("yaml", output, invalid.result, null, null));
		assertThrows(IllegalArgumentException.class, () -> QueryExportWriter.write("csv", output, invalid.result, -1, null));
		assertEquals(0, invalid.nextCalls);
	}

	@Test
	void convertsJdbcTemporalValuesAndNonFiniteNumbers() throws Exception {
		var json = new ObjectMapper().readTree(export("json", new String[] {"timestamp", "infinity", "nan"},
			new Object[] {Timestamp.valueOf("2026-03-09 09:00:01.123456789"), Double.POSITIVE_INFINITY, Float.NaN}));
		assertEquals("2026-03-09T09:00:01.123456789", json.at("/rows/0/0").textValue());
		assertEquals("Infinity", json.at("/rows/0/1").textValue());
		assertEquals("NaN", json.at("/rows/0/2").textValue());
	}

	@Test
	void usesJdbcTypeForZonedTimestampsAndDriverTextForVendorValues() throws Exception {
		var cursor = new Cursor(new String[] {"timestamp", "vendor"}, 1,
			index -> new Object[] {Timestamp.from(java.time.Instant.parse("2026-03-09T09:00:01.123456789Z")), "{1,2}"},
			new int[] {Types.TIMESTAMP_WITH_TIMEZONE, Types.OTHER});
		var output = new ByteArrayOutputStream();
		QueryExportWriter.write("json", output, cursor.result, null, null);
		var json = new ObjectMapper().readTree(output.toByteArray());
		assertEquals("2026-03-09T09:00:01.123456789Z", json.at("/rows/0/0").textValue());
		assertEquals("{1,2}", json.at("/rows/0/1").textValue());
		assertEquals(1, cursor.cells);
	}
	
	@Test
	void preservesRealPgjdbcTimestampsAcrossDstInTextAndBinaryFormats() throws Exception {
		var original = TimeZone.getDefault();
		TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
		try {
			for (boolean binary : List.of(false, true)) {
				var rs = postgresTimestamps(binary);
				var meta = rs.getMetaData();
				assertEquals(Types.TIMESTAMP, meta.getColumnType(1));
				assertEquals(Types.TIMESTAMP, meta.getColumnType(2));
				assertEquals("timestamptz", meta.getColumnTypeName(1));
				assertEquals("timestamp", meta.getColumnTypeName(2));
				assertTrue(rs.next());
				assertEquals(Instant.parse("2026-03-08T07:30:00.123456Z"), ((Timestamp) rs.getObject(1)).toInstant());
				var legacyLocal = (Timestamp) rs.getObject(2);
				assertNotEquals(LocalDateTime.parse("2026-03-08T02:30:00.123456"), legacyLocal.toLocalDateTime());
				var output = new ByteArrayOutputStream();
				assertEquals(new QueryExportWriter.Summary(4, false), QueryExportWriter.write("json", output, postgresTimestamps(binary), null, null));
				var rows = new ObjectMapper().readTree(output.toByteArray()).get("rows");
				assertEquals("2026-03-08T07:30:00.123456Z", rows.at("/0/0").textValue());
				assertEquals("2026-03-08T02:30:00.123456", rows.at("/0/1").textValue());
				assertEquals("2026-11-01T05:30:00.654321Z", rows.at("/1/0").textValue());
				assertEquals("2026-11-01T06:30:00.654321Z", rows.at("/2/0").textValue());
				assertEquals("2026-11-01T01:30:00.654321", rows.at("/1/1").textValue());
				assertEquals(rows.at("/1/1"), rows.at("/2/1"));
				assertTrue(rows.at("/3/0").isNull());
				assertTrue(rows.at("/3/1").isNull());
			}
		}
		finally {
			TimeZone.setDefault(original);
		}
	}
	
	private static ResultSet postgresTimestamps(boolean binary) throws Exception {
		// Use the pinned driver's real metadata, cursor, and timestamp decoders. Only their
		// connection collaborators and server payload are synthetic. There are no resources
		// to close; PgResultSet.close() requires a real PgStatement, not this proxy.
		var executor = (QueryExecutor) Proxy.newProxyInstance(QueryExportWriterTest.class.getClassLoader(),
			new Class<?>[] {QueryExecutor.class}, (proxy, method, args) -> switch (method.getName()) {
				case "getIntegerDateTimes" -> true;
				case "getTimeZone" -> TimeZone.getTimeZone("UTC");
				default -> throw new AssertionError(method);
			});
		var typeInfo = new TypeInfoCache(null, 0);
		var connection = (BaseConnection) Proxy.newProxyInstance(QueryExportWriterTest.class.getClassLoader(),
			new Class<?>[] {BaseConnection.class}, (proxy, method, args) -> switch (method.getName()) {
				case "getTypeInfo" -> typeInfo;
				case "getFieldMetadataCache" -> new LruCache<>(0, 0, false);
				case "getQueryExecutor" -> executor;
				case "getEncoding" -> Encoding.getJVMEncoding("UTF-8");
				case "getLogger" -> java.util.logging.Logger.getLogger("org.postgresql");
				default -> throw new AssertionError(method);
			});
		var statement = (BaseStatement) Proxy.newProxyInstance(QueryExportWriterTest.class.getClassLoader(),
			new Class<?>[] {BaseStatement.class}, (proxy, method, args) -> switch (method.getName()) {
				case "getConnection" -> connection;
				default -> throw new AssertionError(method);
			});
		var fields = new Field[] {new Field("aware", Oid.TIMESTAMPTZ), new Field("local", Oid.TIMESTAMP)};
		for (Field field : fields) {
			field.setMetadata(new FieldMetadata(field.getColumnLabel()));
			if (binary) field.setFormat(Field.BINARY_FORMAT);
		}
		var rows = List.of(
			postgresTuple(binary, "2026-03-08 02:30:00.123456-05", "2026-03-08T07:30:00.123456Z", "2026-03-08T02:30:00.123456"),
			postgresTuple(binary, "2026-11-01 01:30:00.654321-04", "2026-11-01T05:30:00.654321Z", "2026-11-01T01:30:00.654321"),
			postgresTuple(binary, "2026-11-01 01:30:00.654321-05", "2026-11-01T06:30:00.654321Z", "2026-11-01T01:30:00.654321"),
			new Tuple(new byte[2][]));
		var constructor = PgResultSet.class.getDeclaredConstructor(Query.class, BaseStatement.class, Field[].class,
			List.class, ResultCursor.class, int.class, int.class, int.class, int.class, int.class, boolean.class);
		constructor.setAccessible(true);
		return constructor.newInstance(null, statement, fields, rows, null, 0, 0,
			ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY, ResultSet.CLOSE_CURSORS_AT_COMMIT, false);
	}
	
	private static Tuple postgresTuple(boolean binary, String awareText, String instant, String local) {
		if (!binary) return new Tuple(new byte[][] {awareText.getBytes(StandardCharsets.UTF_8),
			local.replace('T', ' ').getBytes(StandardCharsets.UTF_8)});
		var epoch = Instant.parse("2000-01-01T00:00:00Z");
		return new Tuple(new byte[][] {
			ByteBuffer.allocate(Long.BYTES).putLong(ChronoUnit.MICROS.between(epoch, Instant.parse(instant))).array(),
			ByteBuffer.allocate(Long.BYTES).putLong(ChronoUnit.MICROS.between(epoch, LocalDateTime.parse(local).toInstant(ZoneOffset.UTC))).array()
		});
	}
	
	private static byte[] export(String extension, String[] labels, Object[] values) throws Exception {
		var output = new ByteArrayOutputStream();
		var cursor = new Cursor(labels, 1, index -> values);
		assertEquals(new QueryExportWriter.Summary(1, false), QueryExportWriter.write(extension, output, cursor.result, null, "t\".name"));
		return output.toByteArray();
	}

	private static String utf8(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }

	private static org.w3c.dom.Document xml(byte[] bytes) throws Exception {
		return DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
	}

	private static final class Cursor {
		final ResultSet result;
		int nextCalls;
		int cells;

		Cursor(String[] labels, int count, IntFunction<Object[]> rows) {
			this(labels, count, rows, null);
		}

		Cursor(String[] labels, int count, IntFunction<Object[]> rows, int[] types) {
			var meta = (ResultSetMetaData) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {ResultSetMetaData.class},
				(proxy, method, args) -> switch (method.getName()) {
					case "getColumnCount" -> labels.length;
					case "getColumnLabel" -> labels[(int) args[0] - 1];
					case "getColumnType" -> types == null ? Types.VARCHAR : types[(int) args[0] - 1];
					default -> throw new AssertionError(method);
				});
			result = (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {ResultSet.class},
				(proxy, method, args) -> switch (method.getName()) {
					case "getMetaData" -> meta;
					case "next" -> {
						assertTrue(nextCalls <= count, "advanced an exhausted cursor");
						yield ++nextCalls <= count;
					}
					case "getString" -> (String) rows.apply(nextCalls - 1)[(int) args[0] - 1];
					case "getObject" -> {
						assertTrue(nextCalls > 0 && nextCalls <= count);
						cells++;
						yield rows.apply(nextCalls - 1)[(int) args[0] - 1];
					}
					default -> throw new AssertionError(method);
				});
		}
	}
}
