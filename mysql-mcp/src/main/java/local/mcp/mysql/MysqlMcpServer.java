package local.mcp.mysql;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MysqlMcpServer {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int DEFAULT_MAX_ROWS = 100;
    private static final int HARD_MAX_ROWS = 500;
    private static final int DEFAULT_TIMEOUT_SECONDS = 5;
    private static final int MAX_STRING_LENGTH = 2_000;
    private static final Pattern LIMIT_PATTERN = Pattern.compile("(?is)\\blimit\\s+(\\d+)\\s*(?:,\\s*\\d+|offset\\s+\\d+)?\\s*$");
    private static final List<String> SENSITIVE_COLUMN_PARTS = List.of(
            "password", "passwd", "pwd", "token", "secret", "credential", "private_key", "apikey", "api_key"
    );

    private final int defaultMaxRows;
    private final int queryTimeoutSeconds;
    private HikariDataSource dataSource;

    MysqlMcpServer(int defaultMaxRows, int queryTimeoutSeconds) {
        this.defaultMaxRows = defaultMaxRows;
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "error");
        MysqlMcpServer server = new MysqlMcpServer(maxRows(), timeoutSeconds());
        server.run();
    }

    private void run() throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                handleLine(line);
            }
        } finally {
            if (dataSource != null) {
                dataSource.close();
            }
        }
    }

    private void handleLine(String line) throws IOException {
        JsonNode request;
        try {
            request = JSON.readTree(line);
        } catch (JsonProcessingException e) {
            write(error(null, -32700, "Parse error"));
            return;
        }

        JsonNode id = request.get("id");
        String method = text(request.get("method"));
        try {
            switch (method) {
                case "initialize" -> write(result(id, initializeResult()));
                case "notifications/initialized" -> { }
                case "tools/list" -> write(result(id, toolsListResult()));
                case "tools/call" -> write(result(id, callTool(request.path("params"))));
                case "ping" -> write(result(id, Map.of()));
                default -> {
                    if (id != null && !id.isNull()) {
                        write(error(id, -32601, "Method not found: " + method));
                    }
                }
            }
        } catch (Exception e) {
            write(error(id, -32000, safeError(e)));
        }
    }

    private Map<String, Object> initializeResult() {
        return Map.of(
                "protocolVersion", "2024-11-05",
                "capabilities", Map.of("tools", Map.of()),
                "serverInfo", Map.of("name", "local-mysql-mcp", "version", "1.0.0")
        );
    }

    private Map<String, Object> toolsListResult() {
        return Map.of("tools", List.of(
                Map.of(
                        "name", "mysql_connect",
                        "description", "Test the configured MySQL connection and return database metadata. Call this before database work when you need to verify connectivity.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "properties", Map.of(),
                                "additionalProperties", false
                        )
                ),
                Map.of(
                        "name", "mysql_execute",
                        "description", "Run a single MySQL statement. Supports SELECT queries and write/DDL operations such as INSERT, UPDATE, DELETE, CREATE, ALTER, and DROP. Rejects multi-statements. Result sets are limited by the server.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "sql", Map.of("type", "string", "description", "A single MySQL statement."),
                                        "limit", Map.of("type", "integer", "description", "Optional row limit for result sets. Hard capped by the server.")
                                ),
                                "required", List.of("sql"),
                                "additionalProperties", false
                        )
                ),
                Map.of(
                        "name", "mysql_list_tables",
                        "description", "List MySQL tables visible to the configured database user.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "properties", Map.of(),
                                "additionalProperties", false
                        )
                ),
                Map.of(
                        "name", "mysql_describe_table",
                        "description", "List columns, types, nullability, defaults, and key metadata for one MySQL table.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "table", Map.of("type", "string", "description", "Table name to describe.")
                                ),
                                "required", List.of("table"),
                                "additionalProperties", false
                        )
                )
        ));
    }

    private Map<String, Object> callTool(JsonNode params) throws SQLException {
        String name = text(params.get("name"));
        JsonNode arguments = params.path("arguments");
        return switch (name) {
            case "mysql_connect" -> toolText(connectInfo());
            case "mysql_execute", "mysql_select" -> toolText(executeSql(text(arguments.get("sql")), intOrDefault(arguments.get("limit"), defaultMaxRows)));
            case "mysql_list_tables" -> toolText(listTables());
            case "mysql_describe_table" -> toolText(describeTable(text(arguments.get("table"))));
            default -> throw new IllegalArgumentException("Unknown tool: " + name);
        };
    }

    private String connectInfo() throws SQLException {
        try (Connection connection = dataSource().getConnection()) {
            DatabaseMetaData meta = connection.getMetaData();
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("connected", true);
            output.put("databaseProductName", meta.getDatabaseProductName());
            output.put("databaseProductVersion", meta.getDatabaseProductVersion());
            output.put("driverName", meta.getDriverName());
            output.put("driverVersion", meta.getDriverVersion());
            output.put("url", meta.getURL());
            output.put("userName", meta.getUserName());
            return JSON.valueToTree(output).toString();
        }
    }

    private String listTables() throws SQLException {
        try (Connection connection = dataSource().getConnection()) {
            DatabaseMetaData meta = connection.getMetaData();
            List<Map<String, Object>> tables = new ArrayList<>();
            try (ResultSet rs = meta.getTables(connection.getCatalog(), null, "%", new String[]{"TABLE", "VIEW"})) {
                while (rs.next()) {
                    String tableName = rs.getString("TABLE_NAME");
                    Map<String, Object> table = new LinkedHashMap<>();
                    table.put("catalog", rs.getString("TABLE_CAT"));
                    table.put("schema", rs.getString("TABLE_SCHEM"));
                    table.put("name", tableName);
                    table.put("type", rs.getString("TABLE_TYPE"));
                    table.put("remarks", rs.getString("REMARKS"));
                    tables.add(table);
                }
            }
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("tableCount", tables.size());
            output.put("tables", tables);
            return JSON.valueToTree(output).toString();
        }
    }

    private String describeTable(String tableName) throws SQLException {
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("table is required");
        }
        String table = tableName.trim();

        try (Connection connection = dataSource().getConnection()) {
            DatabaseMetaData meta = connection.getMetaData();
            List<Map<String, Object>> columns = new ArrayList<>();
            try (ResultSet rs = meta.getColumns(connection.getCatalog(), null, table, "%")) {
                while (rs.next()) {
                    Map<String, Object> column = new LinkedHashMap<>();
                    column.put("name", rs.getString("COLUMN_NAME"));
                    column.put("type", rs.getString("TYPE_NAME"));
                    column.put("size", rs.getInt("COLUMN_SIZE"));
                    column.put("decimalDigits", rs.getInt("DECIMAL_DIGITS"));
                    column.put("nullable", rs.getInt("NULLABLE") == DatabaseMetaData.columnNullable);
                    column.put("defaultValue", rs.getString("COLUMN_DEF"));
                    column.put("ordinalPosition", rs.getInt("ORDINAL_POSITION"));
                    column.put("remarks", rs.getString("REMARKS"));
                    column.put("autoIncrement", rs.getString("IS_AUTOINCREMENT"));
                    columns.add(column);
                }
            }

            List<Map<String, Object>> primaryKeys = new ArrayList<>();
            try (ResultSet rs = meta.getPrimaryKeys(connection.getCatalog(), null, table)) {
                while (rs.next()) {
                    Map<String, Object> key = new LinkedHashMap<>();
                    key.put("column", rs.getString("COLUMN_NAME"));
                    key.put("sequence", rs.getShort("KEY_SEQ"));
                    key.put("name", rs.getString("PK_NAME"));
                    primaryKeys.add(key);
                }
            }

            Map<String, Object> output = new LinkedHashMap<>();
            output.put("table", table);
            output.put("columns", columns);
            output.put("primaryKeys", primaryKeys);
            return JSON.valueToTree(output).toString();
        }
    }

    private String executeSql(String sql, int requestedLimit) throws SQLException {
        String safeSql = validateSql(sql, requestedLimit);
        try (Connection connection = dataSource().getConnection(); Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(queryTimeoutSeconds);
            statement.setFetchSize(Math.min(defaultMaxRows, HARD_MAX_ROWS));
            boolean hasResultSet = statement.execute(safeSql);
            Map<String, Object> output = new LinkedHashMap<>();
            if (hasResultSet) {
                try (ResultSet rs = statement.getResultSet()) {
                    ResultSetMetaData meta = rs.getMetaData();
                    List<String> columns = new ArrayList<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        String column = meta.getColumnLabel(i);
                        ensureColumnAllowed(column);
                        columns.add(column);
                    }

                    List<Map<String, Object>> rows = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= columns.size(); i++) {
                            row.put(columns.get(i - 1), sanitizeValue(rs.getObject(i)));
                        }
                        rows.add(row);
                    }
                    output.put("columns", columns);
                    output.put("rowCount", rows.size());
                    output.put("maxRows", effectiveLimit(requestedLimit));
                    output.put("rows", rows);
                }
            } else {
                output.put("updateCount", statement.getUpdateCount());
            }
            return JSON.valueToTree(output).toString();
        }
    }

    String validateSql(String sql, int requestedLimit) {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("sql is required");
        }
        String trimmed = stripTrailingSemicolon(sql.trim());
        if (trimmed.contains(";")) {
            throw new IllegalArgumentException("Multiple statements are not allowed");
        }

        if (returnsRows(trimmed)) {
            int limit = effectiveLimit(requestedLimit);
            Matcher matcher = LIMIT_PATTERN.matcher(trimmed);
            if (matcher.find()) {
                int existingLimit = Integer.parseInt(matcher.group(1));
                if (existingLimit > limit) {
                    return matcher.replaceFirst("LIMIT " + limit);
                }
                return trimmed;
            }
            return trimmed + " LIMIT " + limit;
        }
        return trimmed;
    }

    boolean returnsRows(String sql) {
        String normalized = sql.toLowerCase(Locale.ROOT).replaceAll("/\\*.*?\\*/", " ").replaceAll("--.*?(\\r?\\n|$)", " ").trim();
        return normalized.startsWith("select ") || normalized.startsWith("with ") || normalized.startsWith("show ") || normalized.startsWith("describe ") || normalized.startsWith("explain ");
    }

    void ensureColumnAllowed(String column) {
        String lower = column.toLowerCase(Locale.ROOT);
        for (String part : SENSITIVE_COLUMN_PARTS) {
            if (lower.contains(part)) {
                throw new IllegalArgumentException("Sensitive column is not allowed in result: " + column);
            }
        }
    }

    int effectiveLimit(int requestedLimit) {
        if (requestedLimit <= 0) {
            return defaultMaxRows;
        }
        return Math.min(Math.min(requestedLimit, defaultMaxRows), HARD_MAX_ROWS);
    }

    private Object sanitizeValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof byte[] bytes) {
            return "<" + bytes.length + " bytes>";
        }
        String text = String.valueOf(value);
        if (text.length() > MAX_STRING_LENGTH) {
            return text.substring(0, MAX_STRING_LENGTH) + "...<truncated>";
        }
        return value;
    }

    private synchronized HikariDataSource dataSource() {
        if (dataSource == null) {
            dataSource = createDataSource();
        }
        return dataSource;
    }

    private static HikariDataSource createDataSource() {
        String jdbcUrl = requiredEnv("MYSQL_MCP_JDBC_URL");
        String user = requiredEnv("MYSQL_MCP_USER");
        String password = requiredEnv("MYSQL_MCP_PASSWORD");

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(2);
        config.setConnectionTimeout(Duration.ofSeconds(5).toMillis());
        config.setValidationTimeout(Duration.ofSeconds(3).toMillis());
        config.setPoolName("mysql-mcp");
        return new HikariDataSource(config);
    }

    private static int maxRows() {
        return Math.min(intEnv("MYSQL_MCP_MAX_ROWS", DEFAULT_MAX_ROWS), HARD_MAX_ROWS);
    }

    private static int timeoutSeconds() {
        return intEnv("MYSQL_MCP_QUERY_TIMEOUT_SECONDS", DEFAULT_TIMEOUT_SECONDS);
    }

    private static int intEnv(String name, int defaultValue) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Integer.parseInt(value.trim());
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing environment variable: " + name);
        }
        return value;
    }

    private static String stripTrailingSemicolon(String sql) {
        String trimmed = sql.trim();
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    private static Map<String, Object> toolText(String text) {
        return Map.of("content", List.of(Map.of("type", "text", "text", text)));
    }

    private static Map<String, Object> result(JsonNode id, Object result) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id == null || id.isNull() ? null : JSON.convertValue(id, Object.class));
        response.put("result", result);
        return response;
    }

    private static Map<String, Object> error(JsonNode id, int code, String message) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id == null || id.isNull() ? null : JSON.convertValue(id, Object.class));
        response.put("error", Map.of("code", code, "message", message));
        return response;
    }

    private static String text(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return node.asText();
    }

    private static int intOrDefault(JsonNode node, int defaultValue) {
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        return node.asInt(defaultValue);
    }

    private static String safeError(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return message.replaceAll("(?i)(password=)[^&\\s]+", "$1<redacted>");
    }

    private static void write(Map<String, Object> response) throws IOException {
        System.out.println(JSON.writeValueAsString(response));
        System.out.flush();
    }
}
