package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import org.junit.jupiter.api.Test;

class InteractiveSelectLimitsTest {
	private final ObjectMapper mapper = new ObjectMapper();

	@Test
	void advertisesInspectionLimits() {
		ObjectNode request = mapper.createObjectNode().put("method", "tools/list");
		for (JsonNode tool : new McpServer().processNode(request).result.path("tools")) {
			if (!tool.path("name").asText().equals("sql_inspect_schema")) continue;
			JsonNode limits = tool.at("/outputSchema/properties/interactiveSelectLimits");
			assertEquals("integer", limits.at("/properties/defaultRows/type").asText());
			assertEquals(mapper.createArrayNode().add("integer").add("null"), limits.at("/properties/policyMaxRows/type"));
			return;
		}
		throw new AssertionError("sql_inspect_schema is not advertised");
	}

	@Test
	void reportsDefaultAndPolicyCeilingIndependently() throws Exception {
		assertLimits(null, null, 200);
		assertLimits(350, null, 350);
		assertLimits(350, 50, 50);
		assertLimits(350, 500, 350);
	}

	@Test
	void explicitRequestsAndExportsStillUseOnlyThePolicyCeiling() throws Exception {
		Config.Policy noCeiling = Config.parsePolicy(null);
		assertEquals(500, SqlService.applyRowPolicy(500, noCeiling));
		assertNull(SqlService.applyRowPolicy(null, noCeiling));
		Config.Policy ceiling = Config.parsePolicy(mapper.createObjectNode().put("max_rows", 300));
		assertEquals(100, SqlService.applyRowPolicy(100, ceiling));
		assertEquals(300, SqlService.applyRowPolicy(500, ceiling));
		assertEquals(300, SqlService.applyRowPolicy(null, ceiling));
	}

	private void assertLimits(Integer configuredRows, Integer ceiling, int expectedDefault) throws Exception {
		Config config = Config.defaultConfig();
		if (configuredRows != null) {
			ObjectNode override = mapper.createObjectNode();
			override.putObject("query").put("max_rows", configuredRows);
			config = config.applyOverride(override);
		}
		Config.Policy policy = Config.parsePolicy(mapper.createObjectNode().put("max_rows", ceiling));
		MetadataService.IntrospectRequest request = new MetadataService.IntrospectRequest();
		request.includeTables = false;
		request.includeViews = false;
		Config.ConnectionConfig target = new Config.ConnectionConfig();
		target.name = "fixture";
		DatabaseMetaData metadata = (DatabaseMetaData) Proxy.newProxyInstance(getClass().getClassLoader(),
			new Class<?>[] { DatabaseMetaData.class }, (proxy, method, args) -> {
				if (method.getName().equals("getDatabaseProductName")) return "Fixture";
				throw new AssertionError(method);
			});
		Connection connection = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
			new Class<?>[] { Connection.class }, (proxy, method, args) -> {
				if (method.getName().equals("getMetaData")) return metadata;
				throw new AssertionError(method);
			});
		JsonNode limits = new MetadataService(mapper, config).introspect(connection, target, request, policy).path("interactiveSelectLimits");
		assertEquals(expectedDefault, limits.path("defaultRows").intValue());
		if (ceiling == null) assertTrue(limits.path("policyMaxRows").isNull());
		else assertEquals(ceiling.intValue(), limits.path("policyMaxRows").intValue());
	}
}
