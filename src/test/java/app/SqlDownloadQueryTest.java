package app;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import app.Protocol.Response;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SqlDownloadQueryTest {
	private final ObjectMapper mapper = new ObjectMapper();
	private final McpServer server = new McpServer();
	private final SqlService sqlService = new SqlService(mapper, Config.defaultConfig());
	@TempDir Path temp;

	@Test
	void advertisesStaticScopeAndRequiresSqlAndPath() {
		ObjectNode request = mapper.createObjectNode().put("method", "tools/list");
		for (JsonNode tool : server.processNode(request).result.path("tools")) {
			if (!tool.path("name").asText().equals("sql_download_query")) continue;
			JsonNode annotations = tool.path("annotations");
			assertEquals(mapper.createArrayNode().add("read:database"), annotations.path("scopes"));
			assertFalse(annotations.has("dynamic_scopes"));
			assertFalse(annotations.path("preview").asBoolean());
			assertEquals(mapper.createArrayNode().add("sql").add("path"), tool.path("inputSchema").path("required"));
			return;
		}
		fail("sql_download_query is not advertised");
	}

	@Test
	void usesActualClassifierBeforeScopeAndConnectionResolution() throws Exception {
		String path = ".query-export-" + UUID.randomUUID() + ".csv";
		for (String sql : List.of("SELECT 1", "VALUES (1)", "/* comment */ WITH a AS MATERIALIZED (SELECT 1) SELECT * FROM a",
				"WITH changed AS (UPDATE items SET active = false RETURNING id) SELECT * FROM changed",
				"WITH changed AS NOT MATERIALIZED (DELETE FROM items RETURNING id) SELECT * FROM changed",
				"CREATE TABLE test (id INTEGER)", "CALL test()", "EXPLAIN ANALYZE UPDATE items SET active = false", "SHOW TABLES")) {
			ObjectNode args = mapper.createObjectNode().put("sql", sql).put("path", path);
			Response response = call(args, mapper.createObjectNode().put("dynamic_scopes", true));
			if (sqlService.classifySql(sql) == SqlService.SqlType.SELECT) {
				assertEquals("missing required scopes", response.error.message, sql);
				assertEquals("read:database", response.error._meta.path("requested_scopes").get(0).asText());
			}
			else {
				assertSoftError(response, "require a SELECT");
			}
		}
		ObjectNode args = mapper.createObjectNode().put("sql", "SELECT 1").put("path", path);
		ObjectNode meta = mapper.createObjectNode();
		meta.putArray("allowed_scopes").add("read:database");
		meta.putObject("policy").put("allow_select", false);
		assertSoftError(call(args, meta), "disabled by policy");
		meta.remove("policy");
		meta.putArray("denied_scopes").add("read:database");
		assertEquals("missing required scopes", call(args, meta).error.message);
		meta.remove("denied_scopes");
		assertSoftError(call(args, meta), supportsSecureDirectories() ? "connection is required" : "secure directory traversal");
		assertFalse(Files.exists(Path.of(args.path("path").asText())));
	}

	@Test
	void rejectsPreviewInvalidFormatOffsetsAndUnavailableDestinationWithoutJdbc() {
		ObjectNode args = mapper.createObjectNode().put("sql", "SELECT 1").put("path", "never.gz");
		ObjectNode meta = mapper.createObjectNode();
		meta.putArray("allowed_scopes").add("read:database");
		for (String previewKey : List.of("preview", "be.celerex.polymr/preview")) {
			meta.put(previewKey, true);
			assertSoftError(call(args, meta), "do not support preview");
			meta.remove(previewKey);
		}
		assertSoftError(call(args, meta), "path must end in");
		args.put("path", temp.resolve("missing-parent/never.csv").toString());
		assertSoftError(call(args, meta), "missing-parent");
		args.put("offset", 2);
		assertSoftError(call(args, meta), "Unsupported export argument: offset");
		args.remove("offset");
		args.put("max_rows", 2.5);
		assertSoftError(call(args, meta), "positive integer");
		assertFalse(Files.exists(temp.resolve("missing-parent")));
	}

	@Test
	void unsetRootsResolveRelativePathsAgainstCwdAndRejectOutsidePaths() throws Exception {
		Path cwd = Files.createDirectory(temp.resolve("cwd")).toRealPath();
		Path nested = Files.createDirectory(cwd.resolve("nested"));
		Path sibling = Files.createDirectory(temp.resolve("cwd-sibling")).toRealPath();
		Path target = nested.resolve("report.csv");
		assertEquals(target, QueryExportDestination.resolve("nested/report.csv", cwd, null, mapper).path());
		assertEquals(target, QueryExportDestination.resolve(target.toString(), cwd, null, mapper).path());
		for (String outside : List.of("../cwd-sibling/report.csv", sibling.resolve("report.csv").toString())) {
			assertThrows(IOException.class, () -> QueryExportDestination.resolve(outside, cwd, null, mapper));
		}
	}
	
	@Test
	void toolRejectsOutsideProcessCwdBeforeConnectionResolutionWhenRootsAreUnset() throws Exception {
		assumeTrue(System.getenv("POLYMR_FILE_ROOTS") == null);
		Path cwd = Path.of("").toRealPath();
		Path outside = temp.toRealPath();
		assumeTrue(!outside.startsWith(cwd));
		ObjectNode meta = mapper.createObjectNode();
		meta.putArray("allowed_scopes").add("read:database");
		ObjectNode args = mapper.createObjectNode().put("sql", "SELECT 1");
		Path target = outside.resolve("report.csv");
		for (Path path : List.of(target, cwd.relativize(target))) {
			args.put("path", path.toString());
			assertSoftError(call(args, meta), "path must be within cwd or a configured Polymr file root");
		}
		try (var files = Files.list(outside)) {
			assertEquals(0, files.count());
		}
	}
	
	@Test
	void configuredRootsAddToProcessCwdWithoutChangingRelativeResolution() throws Exception {
		assumeTrue(supportsSecureDirectories());
		Path cwd = Files.createDirectory(temp.resolve("cwd"));
		Path primary = Files.createDirectory(temp.resolve("primary"));
		Path secondary = Files.createDirectory(temp.resolve("secondary"));
		Path outside = Files.createDirectory(temp.resolve("outside"));
		Path sentinel = Files.writeString(cwd.resolve("existing.csv"), "only in cwd");
		var roots = mapper.createArrayNode();
		roots.addObject().put("path", primary.toString()).put("primary", true);
		roots.addObject().put("path", secondary.toString()).put("primary", false);
		List<String> paths = List.of("existing.csv", "report.csv", cwd.resolve("abs.csv").toString(),
			primary.resolve("report.csv").toString(), secondary.resolve("report.csv").toString(),
			outside.resolve("report.csv").toString(), "../outside/report.csv");
		Path stdout = temp.resolve("stdout");
		Path stderr = temp.resolve("stderr");
		String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
		String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
		var builder = new ProcessBuilder(java, "-cp", classpath, Main.class.getName())
			.directory(cwd.toFile()).redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
		builder.environment().clear();
		builder.environment().put("POLYMR_FILE_ROOTS", roots.toString());
		// No initialize or connection settings: accepted paths stop before JDBC at "connection is required".
		StringBuilder requests = new StringBuilder();
		for (int i = 0; i < paths.size(); i++) {
			ObjectNode request = mapper.createObjectNode().put("jsonrpc", "2.0").put("id", i).put("method", "tools/call");
			ObjectNode params = request.putObject("params").put("name", "sql_download_query");
			params.putObject("arguments").put("sql", "SELECT 1").put("path", paths.get(i));
			params.putObject("_meta").putArray("allowed_scopes").add("read:database");
			requests.append(mapper.writeValueAsString(request)).append('\n');
		}
		Process process = builder.start();
		try {
			try (var input = process.getOutputStream()) {
				input.write(requests.toString().getBytes(StandardCharsets.UTF_8));
			}
			assertTrue(process.waitFor(15, TimeUnit.SECONDS), "provider did not exit");
			assertEquals(0, process.exitValue(), Files.readString(stderr));
		}
		finally {
			if (process.isAlive()) process.destroyForcibly();
		}
		var responses = Files.readAllLines(stdout);
		assertEquals(paths.size(), responses.size(), responses.toString());
		for (int i = 0; i < paths.size(); i++) {
			Response response = mapper.readValue(responses.get(i), Response.class);
			assertEquals(i, response.id.asInt());
			assertSoftError(response, i == 0 ? "export destination already exists" : i < 5 ? "connection is required"
				: "path must be within cwd or a configured Polymr file root");
		}
		assertEquals("only in cwd", Files.readString(sentinel));
		for (Path directory : List.of(cwd, primary, secondary, outside)) {
			try (var files = Files.list(directory)) {
				assertEquals(directory.equals(cwd) ? List.of(sentinel) : List.of(), files.toList());
			}
		}
	}
	
	@Test
	void resolvesRealRootsAndKeepsExistingFilesAndSymlinksIntact() throws Exception {
		Path cwd = Files.createDirectory(temp.resolve("cwd"));
		Path other = Files.createDirectory(temp.resolve("other"));
		Path external = Files.createDirectory(temp.resolve("cwd-sibling"));
		var roots = mapper.createArrayNode();
		roots.addObject().put("path", cwd.toString()).put("primary", true);
		roots.addObject().put("path", other.toString()).put("primary", false);
		String config = roots.toString();
		assertEquals(cwd.resolve("report.CSV"), QueryExportDestination.resolve("report.CSV", cwd, config, mapper).path());
		var sql = QueryExportDestination.resolve("../other/my.table.SQL", cwd, config, mapper);
		assertEquals(other.resolve("my.table.SQL"), sql.path());
		assertEquals("my.table", sql.tableName());
		assertEquals("sql", sql.extension());
		assertThrows(IOException.class, () -> QueryExportDestination.resolve("../cwd-sibling/out.csv", cwd, config, mapper));
		assertThrows(IOException.class, () -> QueryExportDestination.resolve("report.csv", cwd, "[]", mapper));
		assumeTrue(supportsSecureDirectories());
		Path old = Files.writeString(cwd.resolve("old.csv"), "preserve me");
		var existing = QueryExportDestination.resolve("old.csv", cwd, config, mapper);
		assertThrows(IOException.class, () -> existing.write(output -> fail("existing target must stop before export")));
		assertEquals("preserve me", Files.readString(old));
		Files.createSymbolicLink(cwd.resolve("escape"), external);
		Files.createSymbolicLink(cwd.resolve("dangling.csv"), external.resolve("missing.csv"));
		Files.createSymbolicLink(cwd.resolve("registered"), other);
		assertThrows(IOException.class, () -> QueryExportDestination.resolve("escape/out.csv", cwd, config, mapper));
		var dangling = QueryExportDestination.resolve("dangling.csv", cwd, config, mapper);
		assertThrows(IOException.class, () -> dangling.write(output -> fail("symlink must stop before export")));
		assertEquals(other.resolve("out.csv"), QueryExportDestination.resolve("registered/out.csv", cwd, config, mapper).path());
	}

	@Test
	void publishesOnlyCompletedFileAndCleansUpOnFailure() throws Exception {
		assumeTrue(supportsSecureDirectories());
		var target = QueryExportDestination.resolve("out.csv", temp, null, mapper);
		assertThrows(IOException.class, () -> target.write(output -> {
			output.write(42);
			throw new IOException("failed export");
		}));
		assertFalse(Files.exists(target.path()));
		assertEquals(1, target.write(output -> {
			assertFalse(Files.exists(target.path()));
			output.write(42);
			Files.writeString(target.path(), "late destination");
			return new QueryExportWriter.Summary(1, false);
		}).rowCount());
		assertArrayEquals(new byte[] {42}, Files.readAllBytes(target.path()));
		var blocked = QueryExportDestination.resolve("blocked.csv", temp, null, mapper);
		assertThrows(IOException.class, () -> blocked.write(output -> {
			output.write(42);
			Files.createDirectory(blocked.path());
			return new QueryExportWriter.Summary(1, false);
		}));
		assertTrue(Files.isDirectory(blocked.path()));
		var good = QueryExportDestination.resolve("good.csv", temp, null, mapper);
		assertEquals(1, good.write(output -> {
			output.write(42);
			return new QueryExportWriter.Summary(1, false);
		}).rowCount());
		assertArrayEquals(new byte[] {42}, Files.readAllBytes(good.path()));
		try (var files = Files.list(temp)) {
			assertEquals(List.of("blocked.csv", "good.csv", "out.csv"), files.map(path -> path.getFileName().toString()).sorted().toList());
		}
	}

	@Test
	void postgresStreamsOneQueryWithParamsTimeoutAndOptionalLimit() throws Exception {
		for (Integer limit : Arrays.asList(null, 2)) {
			int[] rows = {0};
			var calls = new ArrayList<String>();
			ResultSetMetaData metadata = jdbc(ResultSetMetaData.class, (method, args) -> switch (method) {
				case "getColumnCount" -> 1;
				case "getColumnLabel" -> "id";
				case "getColumnType" -> Types.INTEGER;
				default -> throw new AssertionError(method);
			});
			ResultSet result = jdbc(ResultSet.class, (method, args) -> switch (method) {
				case "getMetaData" -> metadata;
				case "next" -> ++rows[0] <= 205;
				case "getObject" -> rows[0];
				case "close" -> null;
				default -> throw new AssertionError(method);
			});
			PreparedStatement statement = jdbc(PreparedStatement.class, (method, args) -> {
				calls.add(method + args);
				return method.equals("executeQuery") ? result : null;
			});
			Connection connection = jdbc(Connection.class, (method, args) -> {
				calls.add(method + args);
				return method.equals("prepareStatement") ? statement : null;
			});
			var target = QueryExportDestination.resolve("out.csv", temp, null, mapper);
			var summary = sqlService.streamQuery(connection, "postgresql", "SELECT ?", mapper.createArrayNode().add(42),
				limit, 5000, target, new ByteArrayOutputStream());
			assertEquals(limit == null ? 205 : 2, summary.rowCount());
			assertEquals(limit != null, summary.truncated());
			var expected = new ArrayList<>(List.of("setReadOnly[true]", "setAutoCommit[false]", "prepareStatement[SELECT ?, 1003, 1007]", "setObject[1, 42]"));
			if (limit != null) expected.add("setMaxRows[3]");
			expected.addAll(List.of("setQueryTimeout[5]", limit == null ? "setFetchSize[256]" : "setFetchSize[3]", "executeQuery[]", "close[]"));
			assertEquals(expected, calls);
		}
	}

	private boolean supportsSecureDirectories() throws IOException {
		try (var dir = Files.newDirectoryStream(temp.getRoot())) {
			return dir instanceof SecureDirectoryStream<?>;
		}
	}
	
	private Response call(ObjectNode arguments, ObjectNode meta) {
		ObjectNode request = mapper.createObjectNode().put("method", "tools/call");
		ObjectNode params = request.putObject("params").put("name", "sql_download_query");
		params.set("arguments", arguments);
		params.set("_meta", meta);
		return server.processNode(request);
	}

	private void assertSoftError(Response response, String message) {
		assertNull(response.error);
		assertTrue(response.result.path("isError").asBoolean());
		assertTrue(response.result.path("content").get(0).path("text").asText().contains(message), response.result.toString());
	}

	private static <T> T jdbc(Class<T> type, JdbcCall call) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
			(proxy, method, args) -> call.invoke(method.getName(), args == null ? List.of() : Arrays.asList(args))));
	}

	@FunctionalInterface
	private interface JdbcCall {
		Object invoke(String method, List<Object> arguments);
	}
}
