package kvo.itsnn.dvbalancer.http;

import io.micrometer.core.instrument.MeterRegistry;
import kvo.itsnn.dvbalancer.config.AppProperties;
import kvo.itsnn.dvbalancer.core.DvStatusException;
import kvo.itsnn.dvbalancer.core.DvTransportException;
import kvo.itsnn.dvbalancer.registry.DvServer;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

@Component
public class DvHttpClient {

    private final HttpClient client;
    private final AppProperties.Dv conf;
    private final MeterRegistry meters;

    public DvHttpClient(AppProperties props, MeterRegistry meters) {
        this.conf = props.getDv();
        this.meters = meters;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(conf.getConnectTimeout())
                .build();
    }

    /**
     * Отправка запроса на сервер DV. Тело стримится (не буферизуется).
     * Таймаут действует до заголовков ответа. 5xx = перегружен -> пробуем другой сервер.
     * Если DV прислал x-dv-server — это имя попадает в DvResponse (клиент увидит
     * реальный сервер), иначе используется имя из конфигурации.
     */
    public DvResponse send(DvServer server, String method, String path,
                           Map<String, String> headers, InputStream body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(server.resolve(path))
                .timeout(conf.getResponseTimeout())
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofInputStream(() -> body));
        headers.forEach(b::header);

        long t0 = System.nanoTime();
        final HttpResponse<InputStream> resp;
        try {
            resp = client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {                                   // connect / таймаут
            count(server.getName(), "transport-error");
            server.updateLatency(conf.getResponseTimeout().toMillis() * 1_000); // штраф, мкс
            throw new DvTransportException(server.getName() + ": сеть/таймаут — " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DvTransportException(server.getName() + ": прервано", e);
        }

        String reported = realServerName(resp, server);

        int code = resp.statusCode();
        if (code < 200 || code >= 300) {
            // Ретрай на другом сервере; ответ сохраняем — если «плохо» везде, вернём его клиенту.
            // EMA и health НЕ обновляем: быстрый 404 не должен делать сервер «любимчиком»,
            // а клиентский 404 (несуществующий путь) — «убивать» здоровый сервер.
            count(server.getName(), code < 500 ? "http-4xx" : "http-5xx");
            throw new DvStatusException(server.getName() + ": HTTP " + code,
                    new DvResponse(reported, code, resp.headers().map(), resp.body()));
        }
        server.updateLatency((System.nanoTime() - t0) / 1_000);    // мкс
        server.markSuccess();
        count(server.getName(), "ok");
        return new DvResponse(reported, code, resp.headers().map(), resp.body());
    }

    /**
     * Имя сервера для ответа: x-dv-server от DV, если заголовок есть (сейчас его может
     * не быть — тогда имя из конфигурации). Попутно запоминаем имя и сверяем с конфигом
     * (см. DvServer.setRealName — INFO/WARN в лог). Поиск заголовка без учёта регистра.
     */
    private static String realServerName(HttpResponse<?> resp, DvServer routed) {
        String v = resp.headers().firstValue(DvHeaders.SERVER)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .orElse(null);
        if (v != null) routed.setRealName(v);
        return v != null ? v : routed.getName();
    }

    /** Счётчик запросов по серверам: dv_server_requests_total{server, outcome}. */
    private void count(String server, String outcome) {
        meters.counter("dv.server.requests", "server", server, "outcome", outcome).increment();
    }
}