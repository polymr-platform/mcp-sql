package app;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedWriter;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAccessor;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import org.postgresql.PGResultSetMetaData;

public final class QueryExportWriter {
	private static final Set<String> FORMATS = Set.of("csv", "json", "xml", "sql", "xlsx");
	private static final ObjectMapper JSON = new ObjectMapper();
	private static final int XLSX_COLUMNS = 16_384;
	private static final int XLSX_ROWS = 1_048_576;
	private static final int XLSX_TEXT_LENGTH = 32_767;
	private static final Pattern XLSX_ESCAPE = Pattern.compile("(?i)_x[0-9a-f]{4}_");
	private static final String SHEET_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
	private static final String REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
	private static final String PACKAGE_REL_NS = "http://schemas.openxmlformats.org/package/2006/relationships";

	private QueryExportWriter() {}

	public record Summary(long rowCount, boolean truncated) {}

	/**
	 * Writes UTF-8 data (or an XLSX archive) without closing either caller-owned resource.
	 * A null cap is unlimited. At the cap, only the cursor advances to check for another row.
	 * The caller must discard partial output on failure. LOBs may be materialized one cell at a time.
	 * JSON and XML use positional rows, with labels in a separate header. CSV encodes null as an
	 * unquoted empty field. XLSX stores numbers beyond Excel precision as text and rejects overflow.
	 * SQL is an INSERT script for an existing table, using standard double-quoted identifiers and
	 * doubled apostrophes with no backslash escapes. Replay requires compatible SQL settings and
	 * types (in particular boolean and X'...' binary literals are not accepted by all engines).
	 */
	public static Summary write(String extension, OutputStream output, ResultSet rs, Integer maxRows, String tableName)
			throws IOException, SQLException {
		if (maxRows != null && maxRows < 0) throw new IllegalArgumentException("maxRows cannot be negative");
		var format = extension.toLowerCase(Locale.ROOT);
		if (!FORMATS.contains(format)) throw new IllegalArgumentException("Unsupported export format: " + extension);
		var meta = rs.getMetaData();
		int width = meta.getColumnCount();
		if (format.equals("xlsx") && width > XLSX_COLUMNS) throw new IOException("XLSX supports at most 16384 columns");
		var labels = new String[width];
		var types = new ColumnType[width];
		for (int i = 0; i < width; i++) {
			labels[i] = meta.getColumnLabel(i + 1);
			int jdbcType = meta.getColumnType(i + 1);
			boolean postgresLocal = false;
			if (jdbcType == Types.TIMESTAMP) {
				String typeName = meta.getColumnTypeName(i + 1);
				// pgjdbc reports both timestamp types as TIMESTAMP. Its typed local getter
				// avoids the JVM calendar's DST normalization of zone-less values.
				if ("timestamptz".equalsIgnoreCase(typeName)) jdbcType = Types.TIMESTAMP_WITH_TIMEZONE;
				else postgresLocal = meta instanceof PGResultSetMetaData && "timestamp".equalsIgnoreCase(typeName);
			}
			types[i] = new ColumnType(jdbcType, postgresLocal);
		}
		long limit = maxRows == null ? Long.MAX_VALUE : maxRows;
		return switch (format) {
			case "csv", "sql" -> writeDelimited(output, rs, labels, types, limit, format.equals("sql"), tableName);
			case "json" -> writeJson(output, rs, labels, types, limit);
			case "xml" -> writeXml(output, rs, labels, types, limit, false);
			case "xlsx" -> writeWorkbook(output, rs, labels, types, limit);
			default -> throw new AssertionError(format);
		};
	}

	@FunctionalInterface
	private interface RowWriter {
		void write(long index) throws IOException, SQLException, XMLStreamException;
	}

	private static Summary rows(ResultSet rs, long limit, RowWriter writer) throws IOException, SQLException {
		long count = 0;
		while (rs.next()) {
			if (count == limit) return new Summary(count, true);
			try {
				writer.write(count++);
			}
			catch (XMLStreamException failure) {
				throw new IOException("Could not write export XML", failure);
			}
		}
		return new Summary(count, false);
	}

	private record ColumnType(int jdbc, boolean postgresLocal) {}
	
	private static Object value(ResultSet rs, int index, ColumnType column) throws SQLException, IOException {
		int type = column.jdbc();
		if (column.postgresLocal()) {
			var local = rs.getObject(index, LocalDateTime.class);
			return local == null ? null : local.toString();
		}
		// Ask the driver for the text of vendor values rather than serializing internal JDBC objects.
		if (type == Types.ARRAY || type == Types.STRUCT || type == Types.OTHER || type == Types.DISTINCT
			|| type == Types.JAVA_OBJECT || type == Types.REF || type == Types.ROWID || type == Types.DATALINK) {
			return rs.getString(index);
		}
		Object value = rs.getObject(index);
		if (value instanceof Timestamp timestamp) {
			return type == Types.TIMESTAMP_WITH_TIMEZONE ? timestamp.toInstant().toString() : timestamp.toLocalDateTime().toString();
		}
		if (value instanceof java.sql.Date date) return date.toLocalDate().toString();
		if (value instanceof java.sql.Time time) return time.toLocalTime().toString();
		if (value instanceof java.util.Date date) return date.toInstant().toString();
		if (value instanceof TemporalAccessor) return value.toString();
		if (value instanceof Blob blob) {
			try (var input = blob.getBinaryStream()) { return input.readAllBytes(); }
		}
		if (value instanceof Clob clob) {
			try (Reader reader = clob.getCharacterStream()) {
				var text = new StringWriter();
				reader.transferTo(text);
				return text.toString();
			}
		}
		if (value instanceof SQLXML xml) return xml.getString();
		if (value == null || value instanceof String || value instanceof Boolean || value instanceof byte[] || numeric(value)) return value;
		return value.toString();
	}

	private static boolean numeric(Object value) {
		return value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long
			|| value instanceof BigInteger || value instanceof BigDecimal
			|| value instanceof Double number && Double.isFinite(number)
			|| value instanceof Float number && Float.isFinite(number);
	}

	private static String text(Object value) {
		return value instanceof byte[] bytes ? Base64.getEncoder().encodeToString(bytes) : value.toString();
	}

	private static Summary writeJson(OutputStream output, ResultSet rs, String[] labels, ColumnType[] types, long limit)
			throws IOException, SQLException {
		try (JsonGenerator json = JSON.getFactory().createGenerator(output).disable(JsonGenerator.Feature.AUTO_CLOSE_TARGET)) {
			json.writeStartObject();
			json.writeFieldName("columns");
			json.writeObject(labels);
			json.writeArrayFieldStart("rows");
			Summary summary = rows(rs, limit, index -> {
				json.writeStartArray();
				for (int i = 0; i < labels.length; i++) json.writeObject(value(rs, i + 1, types[i]));
				json.writeEndArray();
			});
			json.writeEndArray();
			json.writeEndObject();
			return summary;
		}
	}

	private static Summary writeDelimited(OutputStream output, ResultSet rs, String[] labels, ColumnType[] types, long limit,
			boolean sql, String tableName) throws IOException, SQLException {
		var writer = new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8.newEncoder()
		.onMalformedInput(CodingErrorAction.REPORT)));
		String insert = null;
		if (sql) {
			var seen = new HashSet<String>();
			var columns = new String[labels.length];
			for (int i = 0; i < labels.length; i++) {
				if (!seen.add(labels[i])) throw new IOException("SQL INSERT cannot represent duplicate column label: " + labels[i]);
				columns[i] = identifier(labels[i]);
			}
			insert = "INSERT INTO " + identifier(tableName) + " (" + String.join(", ", columns) + ") VALUES (";
		}
		else {
			for (int i = 0; i < labels.length; i++) {
				if (i > 0) writer.write(',');
				writer.write(csvField(labels[i]));
			}
			writer.write("\r\n");
		}
		String prefix = insert;
		Summary summary = rows(rs, limit, index -> {
			if (sql) writer.write(prefix);
			for (int i = 0; i < types.length; i++) {
				if (i > 0) writer.write(sql ? ", " : ",");
				Object value = value(rs, i + 1, types[i]);
				if (sql) writer.write(sqlLiteral(value));
				else if (value != null) writer.write(value instanceof Number || value instanceof Boolean ? value.toString() : csvField(text(value)));
			}
			writer.write(sql ? ");\n" : "\r\n");
		});
		writer.flush();
		return summary;
	}

	private static String csvField(String value) {
		return '"' + value.replace("\"", "\"\"") + '"';
	}

	private static String identifier(String name) throws IOException {
		if (name == null || name.isEmpty() || name.indexOf('\0') >= 0) throw new IOException("Invalid SQL export identifier");
		return '"' + name.replace("\"", "\"\"") + '"';
	}

	private static String sqlLiteral(Object value) throws IOException {
		if (value == null) return "NULL";
		if (numeric(value)) return value.toString();
		if (value instanceof Boolean bool) return bool ? "TRUE" : "FALSE";
		if (value instanceof byte[] bytes) return "X'" + HexFormat.of().formatHex(bytes) + "'";
		String text = text(value);
		if (text.indexOf('\0') >= 0) throw new IOException("SQL text literals cannot contain NUL");
		return '\'' + text.replace("'", "''") + '\'';
	}

	private static Summary writeWorkbook(OutputStream output, ResultSet rs, String[] labels, ColumnType[] types, long limit)
			throws IOException, SQLException {
		try (var zip = new ZipOutputStream(new FilterOutputStream(output) {
			@Override public void close() throws IOException { flush(); }
		})) {
			part(zip, "[Content_Types].xml", """
				<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
				<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
				<Default Extension="xml" ContentType="application/xml"/>
				<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
				<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
				</Types>
				""");
			part(zip, "_rels/.rels", relationship("officeDocument", "xl/workbook.xml"));
			part(zip, "xl/_rels/workbook.xml.rels", relationship("worksheet", "worksheets/sheet1.xml"));
			part(zip, "xl/workbook.xml", "<workbook xmlns=\"" + SHEET_NS + "\" xmlns:r=\"" + REL_NS
				+ "\"><sheets><sheet name=\"Results\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
			zip.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
			Summary summary = writeXml(zip, rs, labels, types, limit, true);
			zip.closeEntry();
			return summary;
		}
	}

	private static String relationship(String kind, String target) {
		return "<Relationships xmlns=\"" + PACKAGE_REL_NS + "\"><Relationship Id=\"rId1\" Type=\"" + REL_NS + '/' + kind
			+ "\" Target=\"" + target + "\"/></Relationships>";
	}

	private static void part(ZipOutputStream zip, String path, String content) throws IOException {
		zip.putNextEntry(new ZipEntry(path));
		zip.write(content.getBytes(StandardCharsets.UTF_8));
		zip.closeEntry();
	}

	private static Summary writeXml(OutputStream output, ResultSet rs, String[] labels, ColumnType[] types, long limit, boolean xlsx)
			throws IOException, SQLException {
		try {
			var xml = XMLOutputFactory.newDefaultFactory().createXMLStreamWriter(output, "UTF-8");
			xml.writeStartDocument("UTF-8", "1.0");
			xml.writeStartElement(xlsx ? "worksheet" : "result");
			var references = new String[labels.length];
			if (xlsx) {
				xml.writeDefaultNamespace(SHEET_NS);
				xml.writeStartElement("sheetData");
				xml.writeStartElement("row");
				xml.writeAttribute("r", "1");
				for (int i = 0; i < labels.length; i++) {
					references[i] = columnReference(i + 1);
					cell(xml, references[i] + '1', labels[i]);
				}
			}
			else {
				xml.writeStartElement("columns");
				for (String label : labels) xmlValue(xml, "column", label);
			}
			xml.writeEndElement();
			if (!xlsx) xml.writeStartElement("rows");
			Summary summary = rows(rs, limit, index -> {
				long rowNumber = index + 2;
				if (xlsx && rowNumber > XLSX_ROWS) throw new IOException("XLSX supports at most 1048575 data rows plus a header");
				xml.writeStartElement("row");
				if (xlsx) xml.writeAttribute("r", Long.toString(rowNumber));
				for (int i = 0; i < labels.length; i++) {
					Object value = value(rs, i + 1, types[i]);
					if (xlsx) cell(xml, references[i] + rowNumber, value);
					else xmlValue(xml, "value", value);
				}
				xml.writeEndElement();
			});
			xml.writeEndDocument();
			xml.flush();
			return summary;
		}
		catch (XMLStreamException failure) {
			throw new IOException("Could not write export XML", failure);
		}
	}

	private static boolean xmlCharacter(int cp) {
		return cp == '\t' || cp == '\n' || cp == '\r' || cp >= 0x20 && cp <= 0xD7FF
			|| cp >= 0xE000 && cp <= 0xFFFD || cp >= 0x10000 && cp <= 0x10FFFF;
	}

	private static void xmlValue(XMLStreamWriter xml, String element, Object value) throws IOException, XMLStreamException {
		xml.writeStartElement(element);
		if (value == null) xml.writeAttribute("null", "true");
		else {
			String text = text(value);
			if (value instanceof Boolean) xml.writeAttribute("type", "boolean");
			else if (numeric(value)) xml.writeAttribute("type", "number");
			else if (value instanceof byte[]) xml.writeAttribute("encoding", "base64");
			else if (!text.codePoints().allMatch(QueryExportWriter::xmlCharacter)) {
				xml.writeAttribute("encoding", "base64-utf8");
				var utf8 = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text));
				text = StandardCharsets.US_ASCII.decode(Base64.getEncoder().encode(utf8)).toString();
			}
			int start = 0;
			for (int cr = text.indexOf('\r'); cr >= 0; cr = text.indexOf('\r', start)) {
				xml.writeCharacters(text.substring(start, cr));
				xml.writeEntityRef("#13");
				start = cr + 1;
			}
			xml.writeCharacters(text.substring(start));
		}
		xml.writeEndElement();
	}

	private static String columnReference(int column) {
		var name = new StringBuilder(3);
		while (column > 0) {
			column--;
			name.append((char) ('A' + column % 26));
			column /= 26;
		}
		return name.reverse().toString();
	}

	private static void cell(XMLStreamWriter xml, String address, Object value) throws IOException, XMLStreamException {
		xml.writeStartElement("c");
		xml.writeAttribute("r", address);
		if (value instanceof Boolean || numeric(value) && excelNumber(value.toString())) {
			boolean bool = value instanceof Boolean;
			xml.writeAttribute("t", bool ? "b" : "n");
			xml.writeStartElement("v");
			xml.writeCharacters(bool ? Boolean.TRUE.equals(value) ? "1" : "0" : value.toString());
			xml.writeEndElement();
		}
		else if (value != null) {
			String text = text(value);
			if (text.length() > XLSX_TEXT_LENGTH) throw new IOException("XLSX cell " + address + " exceeds 32767 UTF-16 code units");
			xml.writeAttribute("t", "inlineStr");
			xml.writeStartElement("is");
			xml.writeStartElement("t");
			xml.writeAttribute("xml", "http://www.w3.org/XML/1998/namespace", "space", "preserve");
			xml.writeCharacters(excelText(text));
			xml.writeEndElement();
			xml.writeEndElement();
		}
		xml.writeEndElement();
	}

	private static boolean excelNumber(String number) {
		var decimal = new BigDecimal(number).stripTrailingZeros();
		double magnitude = decimal.abs().doubleValue();
		return decimal.precision() <= 15 && (magnitude == 0 ? decimal.signum() == 0
			: magnitude >= Double.MIN_NORMAL && magnitude <= 9.99999999999999e307);
	}

	private static String excelText(String text) {
		var escaped = new StringBuilder(text.length());
		var tokens = XLSX_ESCAPE.matcher(text);
		for (int i = 0; i < text.length();) {
			int cp = text.codePointAt(i);
			if (!xmlCharacter(cp) || cp == '\r' || cp == '_' && tokens.region(i, text.length()).lookingAt()) {
				escaped.append("_x").append(HexFormat.of().withUpperCase().toHexDigits((char) cp)).append('_');
			}
			else escaped.appendCodePoint(cp);
			i += Character.charCount(cp);
		}
		return escaped.toString();
	}
}
