package kvo.itsnn.dvbalancer.db;

import kvo.itsnn.dvbalancer.config.AppProperties;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.HexFormat;

/**
 * Чтение/запись ID_SED:
 * - MSSQL: UNIQUEIDENTIFIER <-> GUID-строка;
 * - Oracle: RAW(16) <-> hex-строка (32 символа).
 */
public final class IdCodec {

    private IdCodec() { }

    public static String read(ResultSet rs, String column, AppProperties.Dialect dialect) throws SQLException {
        if (dialect == AppProperties.Dialect.ORACLE) {
            byte[] bytes = rs.getBytes(column);
            return bytes == null ? null : HexFormat.of().formatHex(bytes);
        }
        return rs.getString(column);
    }

    public static void set(PreparedStatement ps, int index, String id,
                           AppProperties.Dialect dialect) throws SQLException {
        if (id == null) {
            ps.setNull(index, Types.VARCHAR);
            return;
        }
        if (dialect == AppProperties.Dialect.ORACLE) {
            ps.setBytes(index, HexFormat.of().parseHex(id));   // RAW(16)
        } else {
            ps.setString(index, id);                            // UNIQUEIDENTIFIER
        }
    }
}