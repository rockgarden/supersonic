package com.tencent.supersonic.chat.server.persistence;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertThrows;

public class VersionSchemaH2Test {

    @Test
    public void h2SchemaEnforcesSingleActiveChatAppAndUniqueVersions() throws Exception {
        String schema =
                Files.readString(Path.of("../../launchers/standalone/src/main/resources/db/schema-h2.sql"));
        try (Connection connection =
                DriverManager.getConnection("jdbc:h2:mem:agent_version_schema;DB_CLOSE_DELAY=-1");
                Statement statement = connection.createStatement()) {
            statement.execute(tableDdl(schema, "s2_agent_version"));
            statement.execute(tableDdl(schema, "s2_chat_app_config"));

            statement.executeUpdate("INSERT INTO s2_agent_version "
                    + "(agent_id, version, status, snapshot) VALUES (7, 1, 'draft', '{}')");
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                    "INSERT INTO s2_agent_version "
                            + "(agent_id, version, status, snapshot) VALUES (7, 1, 'draft', '{}')"));

            statement.executeUpdate("INSERT INTO s2_chat_app_config "
                    + "(agent_id, app_key, version, status) "
                    + "VALUES (7, 'S2SQL_PARSER', 1, 'draft')");
            statement.executeUpdate("INSERT INTO s2_chat_app_config "
                    + "(agent_id, app_key, version, status) "
                    + "VALUES (7, 'S2SQL_PARSER', 2, 'archived')");
            statement.executeUpdate("INSERT INTO s2_chat_app_config "
                    + "(agent_id, app_key, version, status) "
                    + "VALUES (7, 'S2SQL_PARSER', 3, 'active')");
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                    "INSERT INTO s2_chat_app_config "
                            + "(agent_id, app_key, version, status) "
                            + "VALUES (7, 'S2SQL_PARSER', 4, 'active')"));
        }
    }

    private String tableDdl(String schema, String tableName) {
        int start = schema.indexOf("CREATE TABLE IF NOT EXISTS " + tableName);
        if (start < 0) {
            throw new IllegalStateException("Missing DDL for " + tableName);
        }
        int end = schema.indexOf("\n);", start);
        if (end < 0) {
            throw new IllegalStateException("Incomplete DDL for " + tableName);
        }
        return schema.substring(start, end + 3);
    }
}
