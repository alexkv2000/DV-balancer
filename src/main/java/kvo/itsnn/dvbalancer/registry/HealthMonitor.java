package kvo.itsnn.dvbalancer.registry;

import kvo.itsnn.dvbalancer.config.AppProperties;
import kvo.itsnn.dvbalancer.http.DvHeaders;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * Периодический опрос всех серверов DV:
 * 1) живость (probe-path) + EMA-латентность — всегда;
 * 2) нагрузка (app.dv.load.path) — только если app.dv.load.enabled=true.
 * Из ответа пробы читается x-dv-server (может отсутствовать) — см. DvHeaders.
 */
@Component
public class HealthMonitor {

    private static final Logger log = LoggerFactory.getLogger(HealthMonitor.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ServerRegistry registry;
    private final HttpClient client;
    private final AppProperties.Dv conf;

    public HealthMonitor(ServerRegistry registry, AppProperties props) {
        this.registry = registry;
        this.conf = props.getDv();
        this.client = HttpClient.newBuilder()
                .connectTimeout(conf.getConnectTimeout())
                .build();
    }

    @Scheduled(fixedDelayString = "${app.dv.probe-interval:5s}")
    public void probeAll() {
        for (DvServer s : registry.all()) {
            if (Thread.currentThread().isInterrupted()) {
                log.info("Опрос DV прерван (shutdown?) — прекращаем цикл");
                return;
            }
            probeHealth(s);
            if (conf.getLoad().isEnabled()) {
                probeLoad(s);
            }
        }
    }

    private void probeHealth(DvServer s) {
        try {
            HttpRequest req = HttpRequest.newBuilder(s.resolve(conf.getProbePath()))
                    .timeout(conf.getProbeTimeout())
                    .GET()
                    .build();
            long t0 = System.nanoTime();
            HttpResponse<Void> resp = client.send(req, HttpResponse.BodyHandlers.discarding());

            // DV может назвать реальный сервер в x-dv-server (заголовка пока может не быть)
            resp.headers().firstValue(DvHeaders.SERVER)
                    .map(String::trim)
                    .filter(v -> !v.isEmpty())
                    .ifPresent(s::setRealName);

            int code = resp.statusCode();
            if (code >= 200 && code < 300) {
                boolean wasDown = !s.isHealthy();
                s.updateLatency((System.nanoTime() - t0) / 1_000);   // мкс
                s.markSuccess();
                if (wasDown) {
                    log.info("DV '{}': проба успешна — возвращаем в ротацию", s.getName());
                }
            } else {
                log.warn("DV '{}': проба -> HTTP {} (ожидался 2xx) — считаем сбоем",
                        s.getName(), code);
                if (s.markFailure()) {
                    log.warn("DV '{}': выведен из ротации", s.getName());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            // прерывание — не вина DV: здоровье не трогаем; флаг увидит probeAll и остановит цикл
        } catch (Exception e) {
            if (s.markFailure()) {
                log.warn("DV '{}': выведен из ротации: {}", s.getName(), e.getMessage());
            } else {
                log.debug("DV '{}': проба не удалась: {}", s.getName(), e.getMessage());
            }
        }
    }

    /**
     * Опрос endpoint нагрузки DV. Ответ — небольшой JSON, например {"load": 42}.
     * При ошибке оставляем предыдущее значение (живость определяет probe-path).
     */
    private void probeLoad(DvServer s) {
        AppProperties.Dv.Load load = conf.getLoad();
        try {
            HttpRequest req = HttpRequest.newBuilder(s.resolve(load.getPath()))
                    .timeout(conf.getProbeTimeout())
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                log.debug("DV {}: load endpoint HTTP {}", s.getName(), resp.statusCode());
                return;
            }
            JsonNode field = JSON.readTree(resp.body()).get(load.getField());
            if (field == null || !field.isNumber()) {
                log.debug("DV {}: в load-ответе нет числового поля '{}'", s.getName(), load.getField());
                return;
            }
            s.updateLoad(load.getMaxValue() > 0 ? field.asDouble() / load.getMaxValue() : 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("DV {}: load endpoint недоступен: {}", s.getName(), e.getMessage());
        }
    }
}