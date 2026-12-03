package kvo.itsnn.dvbalancer.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;

import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Повтор операции при взаимоблокировке в БД:
 * MSSQL — 1205 ("was deadlocked ... Rerun the transaction"), Oracle — ORA-00060.
 */
public final class DbRetry {

    private static final Logger log = LoggerFactory.getLogger(DbRetry.class);

    private DbRetry() { }

    /** Для операций, возвращающих значение (например, выборка документов). */
    public static <T> T run(String what, int attempts, Supplier<T> action) {
        for (int attempt = 1; ; attempt++) {
            try {
                return action.get();
            } catch (RuntimeException e) {
                if (!isDeadlock(e) || attempt >= attempts) {
                    throw e;
                }
                sleepBeforeRetry(what, attempt, attempts, e);
            }
        }
    }

    /** Для операций без возвращаемого значения (например, запись результата). */
    public static void runVoid(String what, int attempts, Runnable action) {
        for (int attempt = 1; ; attempt++) {
            try {
                action.run();
                return;
            } catch (RuntimeException e) {
                if (!isDeadlock(e) || attempt >= attempts) {
                    throw e;
                }
                sleepBeforeRetry(what, attempt, attempts, e);
            }
        }
    }

    private static void sleepBeforeRetry(String what, int attempt, int attempts, RuntimeException e) {
        long backoffMs = 150L * attempt + ThreadLocalRandom.current().nextLong(150);
        log.warn("{}: deadlock в БД (попытка {} из {}), повтор через {} мс — {}",
                what, attempt, attempts, backoffMs, e.getMessage());
        try {
            Thread.sleep(backoffMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    /**
     * Ищет признак deadlock в цепочке причин. Spring 6.2+ переводит 1205 / ORA-00060 /
     * SQLState 40001 в PessimisticLockingFailureException (DeadlockLoserDataAccessException
     * депрекирован и больше не бросается); старые версии Spring тоже покрыты — их подкласс
     * наследует этот тип. Проверка по кодам SQLException остаётся страховкой.
     */
    public static boolean isDeadlock(Throwable t) {
        while (t != null) {
            if (t instanceof PessimisticLockingFailureException) {
                return true;
            }
            if (t instanceof SQLException sql && isDeadlockCode(sql)) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private static boolean isDeadlockCode(SQLException sql) {
        return sql.getErrorCode() == 1205           // MSSQL: deadlock victim
                || sql.getErrorCode() == 60         // Oracle: ORA-00060
                || "40001".equals(sql.getSQLState());
    }
}