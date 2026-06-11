package local.mcp.mysql;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MysqlMcpServerTest {
    @Test
    void rejectsMultipleStatements() {
        MysqlMcpServer server = server();

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> server.validateSql("SELECT * FROM users; DELETE FROM users", 10));
        assertEquals("Multiple statements are not allowed", error.getMessage());
    }

    @Test
    void appliesLimitToRowReturningStatements() {
        MysqlMcpServer server = server();

        assertEquals("SELECT * FROM users LIMIT 10", server.validateSql("SELECT * FROM users", 10));
        assertEquals("SELECT * FROM users LIMIT 10", server.validateSql("SELECT * FROM users LIMIT 100", 10));
        assertEquals("SELECT * FROM users LIMIT 5", server.validateSql("SELECT * FROM users LIMIT 5", 10));
        assertEquals("SHOW TABLES LIMIT 10", server.validateSql("SHOW TABLES", 10));
    }

    @Test
    void doesNotApplyLimitToWriteStatements() {
        MysqlMcpServer server = server();

        assertEquals("INSERT INTO users (name) VALUES ('a')", server.validateSql("INSERT INTO users (name) VALUES ('a')", 10));
        assertEquals("UPDATE users SET name = 'b' WHERE id = 1", server.validateSql("UPDATE users SET name = 'b' WHERE id = 1", 10));
        assertEquals("DELETE FROM users WHERE id = 1", server.validateSql("DELETE FROM users WHERE id = 1", 10));
    }

    @Test
    void effectiveLimitFallsBackAndCapsRequestedLimit() {
        MysqlMcpServer server = new MysqlMcpServer(100, 5);

        assertEquals(100, server.effectiveLimit(0));
        assertEquals(25, server.effectiveLimit(25));
        assertEquals(100, server.effectiveLimit(200));
    }

    @Test
    void rejectsSensitiveResultColumns() {
        MysqlMcpServer server = server();

        assertDoesNotThrow(() -> server.ensureColumnAllowed("user_name"));
        assertThrows(IllegalArgumentException.class, () -> server.ensureColumnAllowed("password_hash"));
        assertThrows(IllegalArgumentException.class, () -> server.ensureColumnAllowed("api_token"));
        assertThrows(IllegalArgumentException.class, () -> server.ensureColumnAllowed("client_secret"));
    }

    private static MysqlMcpServer server() {
        return new MysqlMcpServer(100, 5);
    }
}
