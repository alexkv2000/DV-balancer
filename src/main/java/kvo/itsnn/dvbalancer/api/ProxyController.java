package kvo.itsnn.dvbalancer.api;

import kvo.itsnn.dvbalancer.config.AppProperties;
import kvo.itsnn.dvbalancer.core.*;
import kvo.itsnn.dvbalancer.http.DvHeaders;
import kvo.itsnn.dvbalancer.http.DvHttpClient;
import kvo.itsnn.dvbalancer.http.DvResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import kvo.itsnn.dvbalancer.registry.DvServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * REST-прокси: любой запрос на /proxy/** уходит на наименее загруженный сервер DV.
 * Правила rest: failover есть, ожиданий НЕТ — все серверы заняты/недоступны => сразу 503.
 * Тела запроса и ответа стримятся (100 МБ и больше) — в памяти не буферизуются.
 */
@RestController
public class ProxyController {

    private static final Logger log = LoggerFactory.getLogger(ProxyController.class);
    private static final Set<String> HOP_BY_HOP = Set.of("host", "connection", "content-length",
            "transfer-encoding", "keep-alive", "te", "trailer", "upgrade",
            "proxy-authorization", "proxy-connection",
            DvHeaders.SERVER);   // x-dv-server ставим сами — от DV и от клиента не копируем
    /** Префикс прокси-эндпоинта: общий для маппинга, обрезки пути и перезаписи Location. */
    static final String PROXY_PREFIX = "/proxy";

    private final Dispatcher dispatcher;
    private final DvHttpClient http;
    private final AppProperties.DispatchRules restRules;

    public ProxyController(Dispatcher dispatcher, DvHttpClient http, AppProperties props) {
        this.dispatcher = dispatcher;
        this.http = http;
        this.restRules = props.getDispatch().getRest();
    }

    @RequestMapping(value = PROXY_PREFIX + "/**",
            method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT,
                    RequestMethod.DELETE, RequestMethod.PATCH})
    public void proxy(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String path = extractPath(req);
        Map<String, String> headers = copyRequestHeaders(req);
        addClientIpHeaders(req, headers);   // X-Real-IP = клиент, X-Forwarded-For = балансер (конвенция DV)
        CountingInputStream body = hasBody(req) ? new CountingInputStream(req.getInputStream()) : null;
        try {
            DvResponse dvResp = dispatcher.dispatch(
                    server -> sendToServer(server, req.getMethod(), path, headers, body), restRules);
            writeResponse(resp, dvResp);
        } catch (NonRetryableException e) {
            resp.sendError(502, e.getMessage());
        } catch (DispatchException e) {
            // все серверы заняты/недоступны — сразу ошибка клиенту, без 15/30/45с
            resp.sendError(503, e.getMessage());
        } finally {
            if (body != null) body.close();
        }
    }
    /**
     * IP-заголовки запроса К DV — конвенция команды DV:
     *   X-Real-IP       — IP ОТПРАВИТЕЛЯ (клиента): адрес TCP-сокета, клиент
     *                     подделать его не может (req.getRemoteAddr());
     *   X-Forwarded-For — IP БАЛАНСЕРА, переславшего запрос: интерфейс,
     *                     принявший соединение клиента (req.getLocalAddr()).
     * ВНИМАНИЕ: это НЕ стандартный смысл X-Forwarded-For (стандарт — список
     * «клиент, прокси1, …»). Команда DV читает заголовок иначе — не менять обратно.
     * Присланные клиентом значения оба заголовка затираются: клиенты ходят
     * к балансеру напрямую (TLS терминируем мы), входящая цепочка — спуфинг.
     * Появится доверенный nginx перед балансером — включить
     * server.forward-headers-strategy: native: Tomcat сам восстановит реальный
     * адрес клиента в getRemoteAddr, этот код менять не придётся.
     */
    private void addClientIpHeaders(HttpServletRequest req, Map<String, String> headers) {
        String clientIp = req.getRemoteAddr();     // кто прислал запрос
        String balancerIp = req.getLocalAddr();    // интерфейс балансера, принявший соединение
        headers.keySet().removeIf(h -> h.equalsIgnoreCase(DvHeaders.REAL_IP)
                || h.equalsIgnoreCase(DvHeaders.FORWARDED_FOR));
        headers.put(DvHeaders.REAL_IP, clientIp);
        headers.put(DvHeaders.FORWARDED_FOR, balancerIp);
    }

    /**
     * Одна попытка отправки на конкретный сервер + решение, возможен ли повтор.
     * Повтор возможен, только если тело запроса ещё не начинало отправляться;
     * иначе отдаём то, что успели получить, либо фиксируем 502.
     */
    private DvResponse sendToServer(DvServer server, String method, String path,
                                    Map<String, String> headers, CountingInputStream body) {
        try {
            return http.send(server, method, path, headers, body);
        } catch (DvStatusException e) {
            if (bodyAlreadySent(body)) {
                // ответ получен => тело запроса улетело целиком, повтор невозможен:
                // отдаём ответ сервера как есть (клиент увидит реальный 404, не 502)
                return e.getResponse();
            }
            throw e;              // GET/HEAD — Dispatcher повторит на другом сервере
        } catch (DvTransportException e) {
            if (bodyAlreadySent(body)) {
                throw new NonRetryableException("Тело запроса уже отправлено, повтор невозможен", e);
            }
            throw e;
        }
    }

    /** Статус, заголовки и тело ответа DV — клиенту (тело стримится). */
    private void writeResponse(HttpServletResponse resp, DvResponse dvResp) throws IOException {
        resp.setStatus(dvResp.status());
        copyHeadersToClient(resp, dvResp);
        // реальный сервер DV (x-dv-server от DV, если прислал) либо имя из конфигурации
        resp.setHeader("X-DV-Server", dvResp.server());
        try (InputStream in = dvResp.body()) {
            in.transferTo(resp.getOutputStream());          // стриминг ответа
        } catch (IOException e) {
            onStreamingFailure(resp, e);
        }
    }

    private void copyHeadersToClient(HttpServletResponse resp, DvResponse dvResp) {
        dvResp.headers().forEach((name, values) -> {
            if (HOP_BY_HOP.contains(name.toLowerCase())) return;
            String value = String.join(", ", values);
            if ("location".equalsIgnoreCase(name)) {
                String v = value.trim();
                if (v.startsWith("/")) {
                    value = PROXY_PREFIX + v;               // Location: /CDvService/... -> /proxy/CDvService/...
                }
            }
            resp.setHeader(name, value);                // ← отдаём именно value
        });
    }

    private void onStreamingFailure(HttpServletResponse resp, IOException e) throws IOException {
        if (!resp.isCommitted()) {
            resp.sendError(502, "Обрыв ответа DV");
        } else {
            log.error("Обрыв передачи ответа клиенту: {}", e.getMessage());
        }
    }

    /** Тело запроса уже (хотя бы частично) улетело — безопасного повтора нет. */
    private static boolean bodyAlreadySent(CountingInputStream body) {
        return body != null && body.count() > 0;
    }

    private String extractPath(HttpServletRequest req) {
        String uri = req.getRequestURI();
        int i = uri.indexOf(PROXY_PREFIX);
        String path = i >= 0 ? uri.substring(i + PROXY_PREFIX.length()) : uri;
        if (path.isEmpty()) path = "/";
        if (req.getQueryString() != null) path = path + "?" + req.getQueryString();
        return path;
    }

    private Map<String, String> copyRequestHeaders(HttpServletRequest req) {
        Map<String, String> headers = new LinkedHashMap<>();
        Enumeration<String> names = req.getHeaderNames();
        while (names.hasMoreElements()) {
            String h = names.nextElement();
            if (HOP_BY_HOP.contains(h.toLowerCase())) continue;
            headers.put(h, String.join(", ", Collections.list(req.getHeaders(h))));
        }
        return headers;
    }

    private boolean hasBody(HttpServletRequest req) {
        String m = req.getMethod().toUpperCase();
        if (m.equals("GET") || m.equals("HEAD") || m.equals("DELETE")) return false;
        String cl = req.getHeader("Content-Length");
        String te = req.getHeader("Transfer-Encoding");
        return (cl != null && !"0".equals(cl)) || te != null;
    }

    /** Считает, сколько байт уже забрал HttpClient — чтобы решить, возможен ли retry. */
    static final class CountingInputStream extends InputStream {
        private final InputStream in;
        private long count;

        CountingInputStream(InputStream in) { this.in = in; }

        long count() { return count; }

        @Override public int read() throws IOException {
            int b = in.read();
            if (b >= 0) count++;
            return b;
        }

        @Override public int read(byte[] buf, int off, int len) throws IOException {
            int n = in.read(buf, off, len);
            if (n > 0) count += n;
            return n;
        }

        @Override public void close() throws IOException { in.close(); }
    }
}