package kvo.itsnn.dvbalancer.poll;

import kvo.itsnn.dvbalancer.config.AppProperties;
import kvo.itsnn.dvbalancer.db.IdCodec;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;

public record DocRow(
        String idSed, String idSedAgr, Integer idContrCons, String regNumber,
        LocalDateTime regDate, String codeDds, String codeFb, String signAcc,
        String flagVerify, String molLogin, LocalDateTime molDateEnter,
        String comentTovar, String codeDept) {

    public static DocRow of(ResultSet rs, AppProperties.Dialect dialect) throws SQLException {
        int contr = rs.getInt("ID_CONTR_CONS");
        boolean contrNull = rs.wasNull();
        Timestamp reg = rs.getTimestamp("REG_DATE");
        Timestamp enter = rs.getTimestamp("MOL_DATE_ENTER");
        return new DocRow(
                IdCodec.read(rs, "ID_SED", dialect),
                rs.getString("ID_SED_AGR"),
                contrNull ? null : contr,
                rs.getString("REG_NUMBER"),
                reg == null ? null : reg.toLocalDateTime(),
                rs.getString("CODE_DDS"), rs.getString("CODE_FB"), rs.getString("SIGN_ACC"),
                rs.getString("FLAG_VERIFY"), rs.getString("MOL_LOGIN"),
                enter == null ? null : enter.toLocalDateTime(),
                rs.getString("COMENT_TOVAR"), rs.getString("CODE_DEPT"));
    }
}