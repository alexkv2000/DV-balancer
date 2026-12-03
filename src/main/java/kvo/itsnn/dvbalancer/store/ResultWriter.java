package kvo.itsnn.dvbalancer.store;

import kvo.itsnn.dvbalancer.config.AppProperties;
import kvo.itsnn.dvbalancer.db.DbRetry;
import kvo.itsnn.dvbalancer.db.IdCodec;
import kvo.itsnn.dvbalancer.http.DvResponse;
import kvo.itsnn.dvbalancer.poll.DocRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;

/**
 * Запись результата в temp_DV_EDO_result + перевод строки temp_DV_EDO_test в DONE/ERROR.
 * DV_SERVER — какой сервер DocsVision обработал документ (NULL = не дошло ни до одного).
 */
@Component
public class ResultWriter {

    private static final Logger log = LoggerFactory.getLogger(ResultWriter.class);

    private static final String RESULT_OK = "OK";
    private static final String RESULT_ERROR = "ERROR";
    private static final String STATUS_DONE = "DONE";
    private static final String STATUS_ERROR = "ERROR";

    private final DataSource ds;
    private final AppProperties.Dialect dialect;
    private final String resultTable;
    private final String sourceTable;
    private final long maxStoreBytes;
    private final int retryAttempts;

    public ResultWriter(DataSource ds, AppProperties props) {
        this.ds = ds;
        this.dialect = props.getSource().getDialect();
        this.resultTable = props.getResult().getTable();
        this.sourceTable = props.getSource().getTable();
        this.maxStoreBytes = props.getResult().getMaxStoreBytes();
        this.retryAttempts = props.getDb().getDeadlockRetryAttempts();
    }

    public void writeResult(DocRow row, DvResponse resp) {
        boolean ok = resp.status() >= 200 && resp.status() < 300;
        ResultData data = new ResultData(
                ok ? RESULT_OK : RESULT_ERROR,
                resp.status(),
                resp.server(),
                ok ? null : "HTTP " + resp.status(),
                ok ? STATUS_DONE : STATUS_ERROR);

        if (resp.body() == null) {
            insertWithRetry(row, data, null);
            return;
        }
        Path spool = null;
        try {
            spool = Files.createTempFile("dv_resp_", ".tmp");
            try (InputStream in = new LimitedInputStream(resp.body(), maxStoreBytes)) {
                Files.copy(in, spool, StandardCopyOption.REPLACE_EXISTING);
            }
            insertWithRetry(row, data, spool);
        } catch (IOException e) {
            throw new DvStoreException("Ошибка чтения ответа DV для " + row.idSed(), e);
        } finally {
            if (spool != null) {
                try {
                    Files.deleteIfExists(spool);
                } catch (IOException e) {
                    log.debug("Не удалось удалить спул-файл {}: {}", spool, e.getMessage());
                }
            }
        }
    }

    /** Ошибка до ответа DV: сервера нет (все заняты/недоступны) — DV_SERVER = NULL. */
    public void writeError(DocRow row, String code, String message) {
        insertWithRetry(row,
                new ResultData(RESULT_ERROR, null, null, code + ": " + message, STATUS_ERROR), null);
    }

    private void insertWithRetry(DocRow row, ResultData data, Path spool) {
        DbRetry.runVoid("Запись результата " + row.idSed(), retryAttempts, () -> {
            // на каждую попытку — новый стрим из спул-файла
            try (InputStream body = spool == null ? null : new FileInputStream(spool.toFile())) {
                insertOnce(row, data, body);
            } catch (IOException e) {
                throw new DvStoreException("Не удалось открыть спул-файл " + spool, e);
            }
        });
    }

    private void insertOnce(DocRow row, ResultData data, InputStream body) {
        try (Connection con = ds.getConnection()) {
            con.setAutoCommit(false);
            runTx(con, row, data, body);
        } catch (SQLException e) {
            throw new DvStoreException("Нет соединения с БД при записи результата " + row.idSed(), e);
        }
    }

    private void runTx(Connection con, DocRow row, ResultData data, InputStream body) {
        String insertSql = "INSERT INTO " + resultTable +
                " (ID_SED, RESULT, HTTP_CODE, DV_SERVER, RESPONSE, ERROR_MSG, FINISHED_AT) VALUES (?, ?, ?, ?, ?, ?, ?)";
        String updateSql = "UPDATE " + sourceTable + " SET STATUS = ?, ERROR_MSG = ? WHERE ID_SED = ?";

        try (PreparedStatement ins = con.prepareStatement(insertSql);
             PreparedStatement upd = con.prepareStatement(updateSql)) {

            ins.setString(1, row.idSed());
            ins.setString(2, data.result());
            if (data.httpCode() != null) ins.setInt(3, data.httpCode()); else ins.setNull(3, Types.INTEGER);
            if (data.dvServer() != null && !data.dvServer().isBlank()) ins.setString(4, data.dvServer());
            else ins.setNull(4, Types.VARCHAR);
            if (body != null) {
                // тело читается из спул-файла и стримится в VARBINARY(MAX)/BLOB
                ins.setBlob(5, body);
            } else {
                ins.setNull(5, Types.BLOB);
            }
            if (data.errMsg() != null) ins.setString(6, data.errMsg()); else ins.setNull(6, Types.VARCHAR);
            ins.setTimestamp(7, Timestamp.from(Instant.now()));
            ins.executeUpdate();

            // в исходной таблице ID_SED — UNIQUEIDENTIFIER (MSSQL) или RAW(16) (Oracle)
            upd.setString(1, data.sourceStatus());
            if (data.errMsg() != null) upd.setString(2, data.errMsg()); else upd.setNull(2, Types.VARCHAR);
            IdCodec.set(upd, 3, row.idSed(), dialect);
            upd.executeUpdate();

            con.commit();
        } catch (SQLException e) {
            rollback(con, e);
            throw new DvStoreException("Ошибка записи результата " + row.idSed(), e);
        }
    }

    /** Сбой rollback не должен затирать корневую причину: прикрепляем suppressed и логируем. */
    private void rollback(Connection con, SQLException primary) {
        try {
            con.rollback();
        } catch (SQLException rollbackFailed) {
            primary.addSuppressed(rollbackFailed);
            log.warn("Rollback не удался: {} — соединение закроет try-with-resources",
                    rollbackFailed.getMessage());
        }
    }

    /** Значения, записываемые в result-таблицу и в статус исходной строки. */
    private record ResultData(String result, Integer httpCode, String dvServer,
                              String errMsg, String sourceStatus) { }

    /** Пропускает не более limit байт (затем EOF) — защита от гигантских ответов. */
    static final class LimitedInputStream extends InputStream {
        private final InputStream in;
        private long remaining;

        LimitedInputStream(InputStream in, long limit) {
            this.in = in;
            this.remaining = limit;
        }

        @Override public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = in.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override public int read(byte[] buf, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int n = in.read(buf, off, (int) Math.min(len, remaining));
            if (n > 0) remaining -= n;
            return n;
        }
    }
}