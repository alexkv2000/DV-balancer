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

    @FunctionalInterface
    public interface DvOperation<T> {
        T invoke(DvServer server) throws Exception;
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
        List<Duration> waits = rules.getWaitEscalation();
        long deadlineMs = rules.getDeadline().toMillis();
        long startedAt = System.currentTimeMillis();

        int waitsDone = 0;
        DvTransportException lastError = null;
        DvResponse lastBad = null;                             // последний не-2xx ответ
        Set<DvServer> notServedBy = new LinkedHashSet<>();     // ответили 404 на ЭТОТ запрос

        while (true) {
            Set<String> tried = new HashSet<>();

            for (int i = 0; i < rules.getServersPerCycle(); i++) {
                if (deadlineMs > 0 && System.currentTimeMillis() - startedAt >= deadlineMs) {
                    closeQuietly(lastBad);
                    throw new DispatchException("Превышен общий лимит времени "
                            + rules.getDeadline() + " на попытки отправки", lastError);
                }
                DvServer server = registry.leastLoadedExcluding(tried);
                if (server == null) break;              // всё занято или недоступно
                tried.add(server.getName());
                server.begin();
                try {
                    T result = op.invoke(server);
                    // Успех: перекрёстная проверка — тем, кто до этого ответил 404
                    // на этот же запрос, начисляем сбой health.
                    for (DvServer suspect : notServedBy) {
                        if (suspect != server && suspect.markFailure(
                                "HTTP 404 при 2xx от '" + server.getName() + "' по тому же запросу")) {
                            log.warn("DV '{}': выведен из ротации (404, которого нет у других)",
                                    suspect.getName());
                        }
                    }
                    return result;
                } catch (DvStatusException e) {                // сервер ОТВЕТИЛ не-2xx
                    closeQuietly(lastBad);
                    lastBad = e.getResponse();
                    lastError = e;
                    if (e.getStatus() >= 500) {                // 4xx может быть виной клиента
                        if (server.markFailure("HTTP " + e.getStatus())) {
                            log.warn("DV '{}': выведен из ротации", server.getName());
                        }
                    } else if (e.getStatus() == 404) {
                        notServedBy.add(server);               // проверим на успехе другого
                    }
                    meters.counter("dv.server.retries", "server", server.getName()).increment();
                    log.warn("DV '{}': HTTP {} — пробуем другой сервер", server.getName(), e.getStatus());
                } catch (DvTransportException e) {             // повтор на другом сервере
                    lastError = e;
                    if (server.markFailure(e.getMessage())) {
                        log.warn("DV '{}': выведен из ротации", server.getName());
                    }
                    meters.counter("dv.server.retries", "server", server.getName()).increment();
                    log.warn("DV '{}': {} — пробуем другой сервер", server.getName(), e.getMessage());
                } catch (NonRetryableException e) {
                    closeQuietly(lastBad);
                    throw e;
                } catch (Exception e) {                        // бизнес-ошибка — не ретраим
                    closeQuietly(lastBad);
                    throw new DispatchException("Ошибка на сервере " + server.getName(), e);
                } finally {
                    server.end();
                }
            }
            // Хоть один сервер ОТВЕТИЛ (пусть не 2xx) — ждать бессмысленно, путь не
            // обслуживается нигде: возвращаем последний ответ. Клиент увидит реальный
            // 404/500 от DV, документ запишется в ERROR — видно оператору, а не висит в IN_PROGRESS.
            if (lastBad != null) {
                @SuppressWarnings("unchecked")
                T answer = (T) lastBad;
                return answer;
            }
            if (waits.isEmpty()) {
                throw new DispatchException("Нет доступных серверов DocsVision"
                        + (lastError == null ? "" : "; последняя ошибка: " + lastError.getMessage()),
                        lastError);
            }
            if (!rules.isRepeatLastWaitForever() && waitsDone >= waits.size()) {
                throw new DispatchException("Серверы DocsVision заняты или недоступны, "
                        + "исчерпаны попытки (ожидания " + waits + ")"
                        + (lastError == null ? "" : "; последняя ошибка: " + lastError.getMessage()),
                        lastError);
            }

            long ms = waits.get(Math.min(waitsDone, waits.size() - 1)).toMillis();
            log.warn("Все серверы DV заняты/недоступны — пауза {} мс (ожидание №{})", ms, waitsDone + 1);
            try {
                Thread.sleep(ms);   // виртуальный поток — ничего не блокируем
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                closeQuietly(lastBad);
                throw new DispatchException("Ожидание прервано", e);
            }
            waitsDone++;
        }
    }

    private static void closeQuietly(DvResponse r) {
        if (r != null) r.close();
    }
}