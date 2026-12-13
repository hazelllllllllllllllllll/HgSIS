package org.hydrogen.dr.sqlserver;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Opens plain JDBC connections for the rehearsal. The service never sees a JDBC URL or credential, so
 * none can leak into a report or log. Connections are closed by the service; return unpooled ones.
 */
@FunctionalInterface
public interface ConnectionFactory {

    /** @param database the database to open in, or {@code null} for the server's default (master) */
    Connection open(String database) throws SQLException;
}
