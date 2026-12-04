package kvo.itsnn.dvbalancer.core;

import io.micrometer.core.instrument.MeterRegistry;
import kvo.itsnn.dvbalancer.config.AppProperties;
import kvo.itsnn.dvbalancer.http.DvResponse;
import kvo.itsnn.dvbalancer.registry.DvServer;
import kvo.itsnn.dvbalancer.registry.ServerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Component
public class Dispatcher {

    private static final Logger log = LoggerFactory.getLogger(Dispatcher.class);

    private final ServerRegistry registry;
    private final MeterRegistry meters;

    public Dispatcher(ServerRegistry registry, MeterRegistry meters) {
        this.registry = registry;
        this.meters = meters;
    }

    /**
     * Одна попытка операции на одном сервере. Транспортные ошибки и не-2xx ответы
     * НЕ бросаются наружу — Dispatcher сам решает, повторять ли и на ком.
     */
    @FunctionalInterface
    public interface DvOperation<T> {
        T invoke(DvServer server);
    }

    /**
     * Отправка на наименее загруженный сервер по заданным правилам.
     *
     * Правила queue (документы из таблицы): failover + паузы 15с->30с->45с,
     *   repeat-last-wait-forever=true — ретрай по 45с бесконечно, документ дождётся сервер.
     *
     * Правила rest (REST-клиенты): только failover, wait-escalation=[] —
     *   если все заняты/недоступны, вызывающий СРАЗУ получает DispatchException (HTTP 503).
     *
     * Перекрёстная проверка 404: если сервер ответил 404, а ДРУГОЙ сервер на тот же
     * запрос — 2xx, «404-авший» полумёртв (IsAlive жив, методы — нет) и получает +1
     * к сбоям health. 3 таких запроса -> вывод из ротации за секунды, не дожидаясь
     * пробы. Клиентский 404 (несуществующий путь) безопасен: он будет на всех
     * серверах цикла, успеха не случится — штрафов не будет.
     */
    public <T> T dispatch(DvOperation<T> op, AppProperties.DispatchRules rules) {
        DispatchState st = new DispatchState(rules);
        while (true) {
            CycleResult<T> result = runCycle(op, rules, st);
            if (result.answered()) {
                return result.value();
            }
            awaitNextCycle(rules, st);        // пауза 15/30/45с либо DispatchException
        }
    }

    /** Цикл из serversPerCycle попыток: успех или последний не-2xx — ответ; все заняты — «нет ответа». */
    private <T> CycleResult<T> runCycle(DvOperation<T> op, AppProperties.DispatchRules rules, DispatchState st) {
        Set<String> tried = new HashSet<>();
        for (int i = 0; i < rules.getServersPerCycle(); i++) {
            throwOnDeadline(rules, st);
            DvServer server = registry.leastLoadedExcluding(tried);
            if (server == null) break;              // всё занято или недоступно
            tried.add(server.getName());
            server.begin();
            CycleResult<T> result;
            try {
                result = attemptOnServer(op, server, st);
            } finally {
                server.end();
            }
            if (result.answered()) {
                return result;                       // ответ есть — цикл закончен
            }
            // сбой на этом сервере — к следующему в ТОМ ЖЕ цикле (failover)
        }
        return answerIfAny(st);
    }

    /** Одна попытка на сервере: все решения о повторе, ротации и возврате ответа — здесь. */
    private <T> CycleResult<T> attemptOnServer(DvOperation<T> op, DvServer server, DispatchState st) {
        try {
            T result = op.invoke(server);
            closeQuietly(st.lastBad);               // неудачный ответ другого сервера больше не нужен
            st.lastBad = null;
            crossCheck404(server, st);              // успех: накажем 404-авших на этом же запросе
            return CycleResult.answer(result);
        } catch (DvStatusException e) {             // сервер ОТВЕТИЛ не-2xx
            closeQuietly(st.lastBad);
            st.lastBad = e.getResponse();
            st.lastError = e;
            if (e.getStatus() >= 500) {             // 4xx может быть виной клиента
                server.markFailure("HTTP " + e.getStatus());
            } else if (e.getStatus() == 404) {
                st.notServedBy.add(server);         // проверим на успехе другого
            }
            recordRetry(server, "HTTP " + e.getStatus());
            return CycleResult.noAnswer();
        } catch (DvTransportException e) {          // повтор на другом сервере
            st.lastError = e;
            server.markFailure(e.getMessage());
            recordRetry(server, e.getMessage());
            return CycleResult.noAnswer();
        } catch (NonRetryableException e) {         // повтор невозможен (тело запроса улетело)
            closeQuietly(st.lastBad);
            throw e;
        } catch (Exception e) {                     // бизнес-ошибка — не ретраим
            closeQuietly(st.lastBad);
            throw new DispatchException("Ошибка на сервере " + server.getName(), e);
        }
    }

    /** Пауза между циклами по схеме 15с->30с->45с(∞); DispatchException — если ждать нельзя или нечем. */
    private void awaitNextCycle(AppProperties.DispatchRules rules, DispatchState st) {
        if (st.waits.isEmpty()) {
            throw new DispatchException("Нет доступных серверов DocsVision" + lastErrorSuffix(st), st.lastError);
        }
        if (!rules.isRepeatLastWaitForever() && st.waitsDone >= st.waits.size()) {
            throw new DispatchException("Серверы DocsVision заняты или недоступны, "
                    + "исчерпаны попытки (ожидания " + st.waits + ")" + lastErrorSuffix(st), st.lastError);
        }
        long ms = st.waits.get(Math.min(st.waitsDone, st.waits.size() - 1)).toMillis();
        log.warn("Все серверы DV заняты/недоступны — пауза {} мс (ожидание №{})", ms, st.waitsDone + 1);
        try {
            Thread.sleep(ms);   // виртуальный поток — ничего не блокируем
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            closeQuietly(st.lastBad);
            throw new DispatchException("Ожидание прервано", e);
        }
        st.waitsDone++;
    }

    private void throwOnDeadline(AppProperties.DispatchRules rules, DispatchState st) {
        if (st.deadlineMs > 0 && System.currentTimeMillis() - st.startedAt >= st.deadlineMs) {
            closeQuietly(st.lastBad);
            throw new DispatchException("Превышен общий лимит времени "
                    + rules.getDeadline() + " на попытки отправки", st.lastError);
        }
    }

    /** Успех: перекрёстная проверка — тем, кто до этого ответил 404 на этот же запрос, +1 к сбоям health. */
    private void crossCheck404(DvServer server, DispatchState st) {
        for (DvServer suspect : st.notServedBy) {
            if (suspect != server) {                // сам только что ответил 2xx — не наказываем
                suspect.markFailure("HTTP 404 при 2xx от '" + server.getName() + "' по тому же запросу");
            }
        }
    }

    private void recordRetry(DvServer server, String reason) {
        meters.counter("dv.server.retries", "server", server.getName()).increment();
        log.warn("DV '{}': {} — пробуем другой сервер", server.getName(), reason);
    }

    private static String lastErrorSuffix(DispatchState st) {
        return st.lastError == null ? "" : "; последняя ошибка: " + st.lastError.getMessage();
    }

    /**
     * Хоть один сервер ОТВЕТИЛ (пусть не 2xx) — ждать бессмысленно, путь не
     * обслуживается нигде: возвращаем последний ответ. Клиент увидит реальный
     * 404/500 от DV, документ запишется в ERROR — видно оператору, а не висит в IN_PROGRESS.
     */
    @SuppressWarnings("unchecked")
    private <T> CycleResult<T> answerIfAny(DispatchState st) {
        return st.lastBad == null
                ? CycleResult.noAnswer()
                : CycleResult.answer((T) st.lastBad);
    }

    private static void closeQuietly(DvResponse r) {
        if (r != null) r.close();
    }

    /** Изменяемое состояние ОДНОЙ отправки: накапливается между циклами. */
    private static final class DispatchState {
        final List<Duration> waits;                    // прочитаны один раз при старте
        final long deadlineMs;                         // 0 = без лимита
        final long startedAt = System.currentTimeMillis();
        final Set<DvServer> notServedBy = new LinkedHashSet<>();   // ответили 404 на ЭТОТ запрос
        int waitsDone = 0;
        DvTransportException lastError = null;
        DvResponse lastBad = null;                     // последний не-2xx ответ

        DispatchState(AppProperties.DispatchRules rules) {
            this.waits = rules.getWaitEscalation();
            this.deadlineMs = rules.getDeadline().toMillis();
        }
    }

    /**
     * Ответ цикла: отличает «ответа нет — все заняты» от законного null-результата
     * операции. Поэтому флаг, а не Optional: Optional.empty() слил бы эти два случая.
     */
    private record CycleResult<T>(boolean answered, T value) {

        static <T> CycleResult<T> answer(T value) { return new CycleResult<>(true, value); }

        static <T> CycleResult<T> noAnswer() { return new CycleResult<>(false, null); }
    }
}