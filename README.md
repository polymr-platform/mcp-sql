# mcp-sql

MCP server for JDBC-backed SQL access. It provides tools for SQL execution and schema introspection.
It is part of the [polymr platform](https://polymr-platform.github.io/).

## Features

1) Preview mode for DML by running query and rolling back transaction.

2) Dynamic introspection of SQL to determine which permissions are needed to run it, prompting for the ones that are not granted yet. This gives you full control to choose the level of autonomy you want the LLM agent to have. 

For example if database writing is not automatically approved, you can get a preview showing you exactly what change the LLM wants to do.

![SQL approval request](assets/approval-request-example.png)

3) You can define multiple jdbc connections (with pooling), you can then use a policy to dynamically switch one is the default, allowing easy environmental switching.

![SQL approval request](assets/tag-example.png)
![SQL approval request](assets/tag-update-example.png)

4) Supports SSH tunneling to reach databases.

5) Uses MCP Apps to show the results of a query in a table.

## Tools

### sql_query

Run SQL statements (SELECT/DML/DDL).

Input:
- `sql` (required): SQL statement
- `params` (optional): positional parameters for `?` placeholders
- `max_rows` (optional): override max rows for SELECT
- `offset` (optional): row offset for pagination (SELECT only)

Parameter mapping:
- JSON `null` binds as SQL `NULL`
- JSON numbers bind as numeric JDBC values
- JSON booleans bind as boolean JDBC values
- JSON strings bind as text
- JSON arrays bind as JDBC SQL arrays when all elements are scalar values

PostgreSQL vectors:
- Use `params` with a JSON array for the embedding, then cast it explicitly in SQL.
- Example with pgvector: `select * from documents where embedding = ?::vector`
- Example with distance operators: `select id, content from documents order by embedding <-> ?::vector limit 5`
- For plain PostgreSQL array columns, use a native array type in SQL, for example `where tags @> ?::text[]`
- Nested JSON arrays are passed through as nested JDBC arrays when supported by the driver, but pgvector itself expects a single 1-D vector value.
- If your pgvector setup requires a specific input format, keep the cast in SQL so the database handles the conversion.

### sql_download_query

Export one SELECT result to a new file on the MCP server. The tool uses the same SQL classifier, connection selection, SELECT policy, timeout, and parameter binding as `sql_query`. It requires the static `read:database` scope and does not support Preview. Use database credentials restricted to reads; SQL classification and the driver's read-only hint do not replace database grants.

- `sql` and `path` are required. The extension selects CSV, JSON, XML, SQL, or XLSX (case-insensitive). For `.sql`, the filename without its extension is one quoted table identifier, not a name inferred from the query. The export contains INSERT statements for an existing table, is not executed, and requires compatible SQL quoting settings when replayed. CSV preserves text as data; import untrusted CSV as text if the spreadsheet would otherwise interpret cell values as formulas.
- `params` is optional and binds positional `?` placeholders. `max_rows` is optional; the lower of the requested and policy limits applies if both are supplied. Without either, there is no interactive row cap; format limits still apply. The tool has no `offset` argument: put pagination and a stable ordering in the SQL when needed.
- Relative paths resolve from the process cwd. Absolute paths are allowed within cwd or an existing root registered in `POLYMR_FILE_ROOTS`. The parent directory must already exist and resolve inside a permitted root. The JDK filesystem provider must support `SecureDirectoryStream` and POSIX file permissions (verified on Linux; the standard Windows provider is unsupported). An existing destination, including a symlink, is rejected before the query starts. Completed output is renamed through the same open parent directory; a destination created after preflight may be replaced. The open handle prevents redirection through a substituted path, but does not prevent the opened directory itself being moved out of the allowed root. Export only to directories whose topology is controlled by the workspace operator.
- Successful calls return the requested `path`, `rowCount`, and `truncated`, not the result rows. The file is local to the server, not a browser download URL. Export consumes a forward-only JDBC result; cursor buffering and timeout behavior depend on the driver and its connection settings.

### sql_inspect_schema

Inspect schemas, tables, columns, and relationships. Column details are opt-in via `include_columns`, independently of `search`.

- `schema` is a JDBC schema pattern. `search` is an optional array of name patterns, matched against unqualified names before pagination. Terms are trimmed, case-insensitive, and ORed. A term without `*` or `%` is exact; either wildcard enables pattern matching, which also interprets most other regex metacharacters.
- `limit` is a positive object count (default: configured `introspect.limit`, initially 200); `offset` is zero-based (default: 0). Advance by returned `objectCount`, not by the number of objects displayed by the client. `truncated` can also indicate the metadata token budget, so it is not a guarantee of another page.
- `structuredContent.interactiveSelectLimits` reports `defaultRows` (configured `query.max_rows`, initially 200, lowered by policy if applicable) and `policyMaxRows` (the ceiling for explicit `sql_query.max_rows`, or `null` if there is no policy ceiling). These are for interactive SELECT under the inspection call's runtime and policy, not DML Preview or export defaults. Read them from an existing inspection call with the same runtime and tags as Run.

## Development

Build the server:
```
mvn -q -DskipTests package
```

Build a native executable (requires GraalVM):
```
mvn -q -DskipTests -Pnative package
```
The binary is written to `target/mcp-sql` (or `target/mcp-sql.exe` on Windows).

Print the config schema:
```
java -jar target/mcp-sql-0.1.0-SNAPSHOT.jar --print-config-schema
```
