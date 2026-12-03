package kvo.itsnn.dvbalancer.poll;

import jakarta.annotation.PreDestroy;
import kvo.itsnn.dvbalancer.config.AppProperties;
import kvo.itsnn.dvbalancer.db.DbRetry;
import kvo.itsnn.dvbalancer.db.IdCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Каждые poll-interval забирает до batch-size строк NEW и раскидывает по воркерам. */
@Component
@ConditionalOnProperty(prefix = "app.source", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SourcePoller {

    private static final Logger log = LoggerFactory.getLogger(SourcePoller.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final RowProcessor processor;
    private final AppProperties.Source conf;
    private final String table;
    private final int dbRetryAttempts;
    private final Semaphore permits;      // backpressure: пока воркеры заняты, новые строки не берём
    private final ExecutorService workers;

    public SourcePoller(JdbcTemplate jdbc, PlatformTransactionManager tm,
                        RowProcessor processor, AppProperties props) {
        this.jdbc = jdbc;
        this.processor = processor;
        this.conf = props.getSource();
        this.table = conf.getTable();
        this.tx = new TransactionTemplate(tm);
        this.dbRetryAttempts = props.getDb().getDeadlockRetryAttempts();
        this.permits = new Semaphore(conf.getWorkerParallelism());
        this.workers = Executors.newVirtualThreadPerTaskExecutor();
    }

    @Scheduled(fixedDelayString = "${app.source.poll-interval:PT2M}",
            initialDelayString = "${app.source.poll-initial-delay:10s}")
    public void poll() {
        int n = Math.min(conf.getBatchSize(), permits.availablePermits());
        if (n <= 0) {
            log.info("Все воркеры заняты (ждут DV) — новые документы не забираем");
            return;
        }
        List<DocRow> rows = claim(n);
        for (DocRow row : rows) {
            permits.acquireUninterruptibly();
            workers.submit(() -> {
                try {
                    processor.process(row);
                } catch (Exception e) {
                    log.error("Ошибка обработки документа {}", row.idSed(), e);
                } finally {
                    permits.release();
                }
            });
        }
        if (!rows.isEmpty()) log.info("Забрано документов: {}", rows.size());
    }

    /**
     * Атомарно (READPAST / SKIP LOCKED) переводит до n строк NEW -> IN_PROGRESS.
     * При deadlock — повтор всей выборки (транзакция короткая и без побочных эффектов).
     * ID_SED IS NOT NULL — защита от строк без идентификатора (иначе зависнут в IN_PROGRESS).
     */
    private List<DocRow> claim(int n) {
        String select = switch (conf.getDialect()) {
            case MSSQL -> ("""
                    SELECT TOP (?) ID_SED, ID_SED_AGR, ID_CONTR_CONS, REG_NUMBER, REG_DATE, CODE_DDS, CODE_FB,
                           SIGN_ACC, FLAG_VERIFY, MOL_LOGIN, MOL_DATE_ENTER, COMENT_TOVAR, CODE_DEPT
                      FROM %s WITH (UPDLOCK, READPAST, ROWLOCK)
                     WHERE STATUS = 'NEW' AND ID_SED IS NOT NULL
                    """).formatted(table);
            case ORACLE -> ("""
                    SELECT ID_SED, ID_SED_AGR, ID_CONTR_CONS, REG_NUMBER, REG_DATE, CODE_DDS, CODE_FB,
                           SIGN_ACC, FLAG_VERIFY, MOL_LOGIN, MOL_DATE_ENTER, COMENT_TOVAR, CODE_DEPT
                      FROM %s
                     WHERE STATUS = 'NEW' AND ID_SED IS NOT NULL AND ROWNUM <= ?
                       FOR UPDATE SKIP LOCKED
                    """).formatted(table);
        };
        List<DocRow> rows = DbRetry.run("Выборка документов из " + table, dbRetryAttempts, () ->
                tx.execute(status -> {
                    List<DocRow> r = jdbc.query(select, (rs, rowNum) -> DocRow.of(rs, conf.getDialect()), n);
                    for (DocRow row : r) {
                        jdbc.update(con -> {
                            PreparedStatement ps = con.prepareStatement(
                                    "UPDATE " + table + " SET STATUS = 'IN_PROGRESS', CLAIMED_AT = ? WHERE ID_SED = ?");
                            ps.setTimestamp(1, Timestamp.from(Instant.now()));
                            IdCodec.set(ps, 2, row.idSed(), conf.getDialect());
                            return ps;
                        });
                    }
                    return r;
                }));
        return rows == null ? List.of() : rows;
    }

    /** Мягкая остановка: даём воркерам до 60 с дописать результаты до закрытия пула БД. */
    @PreDestroy
    void onShutdown() {
        workers.shutdown();
        try {
            if (!workers.awaitTermination(60, TimeUnit.SECONDS)) {
                log.warn("Воркеры не завершились за 60 с — прерываем");
                workers.shutdownNow();
            }
        } catch (InterruptedException e) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}