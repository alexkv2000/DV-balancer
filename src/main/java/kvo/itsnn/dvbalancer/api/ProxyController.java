package kvo.itsnn.dvbalancer.api;

import kvo.itsnn.dvbalancer.config.AppProperties;
import kvo.itsnn.dvbalancer.core.*;
import kvo.itsnn.dvbalancer.http.DvHeaders;
import kvo.itsnn.dvbalancer.http.DvHttpClient;
import kvo.itsnn.dvbalancer.http.DvResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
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

    private final Dispatcher dispatcher;
    private final DvHttpClient http;
    private final AppProperties.DispatchRules restRules;

    public ProxyController(Dispatcher dispatcher, DvHttpClient http, AppProperties props) {
        this.dispatcher = dispatcher;
        this.http = http;
        this.restRules = props.getDispatch().getRest();
    }

    @RequestMapping(value = "/proxy/**",
            method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT,
                    RequestMethod.DELETE, RequestMethod.PATCH})
    public void proxy(HttpServletRequest req, HttpServletResponse resp) throws IOException {

        String path = extractPath(req);
        Map<String, String> headers = copyRequestHeaders(req);
        CountingInputStream body = hasBody(req) ? new CountingInputStream(req.getInputStream()) : null;

        try {
            DvResponse dvResp = dispatcher.dispatch(server -> {
                try {
                    return http.send(server, req.getMethod(), path, headers, body);
                } catch (DvStatusException e) {
                    if (body != null && body.count() > 0) {
                        // ответ получен => тело запроса улетело целиком, повтор невозможен:
                        // отдаём ответ сервера как есть (клиент увидит реальный 404, не 502)
                        return e.getResponse();
                    }
                    throw e;              // GET/HEAD — Dispatcher повторит на другом сервере
                } catch (DvTransportException e) {
                    if (body != null && body.count() > 0) {
                        throw new NonRetryableException("Тело запроса уже отправлено, повтор невозможен", e);
                    }
                    throw e;
                }
            }, restRules);

            resp.setStatus(dvResp.status());
            dvResp.headers().forEach((name, values) -> {
                if (!HOP_BY_HOP.contains(name.toLowerCase())) {
                    resp.setHeader(name, String.join(", ", values));
                }
            });
            // реальный сервер DV (x-dv-server от DV, если прислал) либо имя из конфигурации
            resp.setHeader("X-DV-Server", dvResp.server());
            try (InputStream in = dvResp.body()) {
                in.transferTo(resp.getOutputStream());          // стриминг ответа
            } catch (IOException e) {
                if (!resp.isCommitted()) resp.sendError(502, "Обрыв ответа DV");
                else log.error("Обрыв передачи ответа клиенту: {}", e.getMessage());
            }
        } catch (NonRetryableException e) {
            resp.sendError(502, e.getMessage());
        } catch (DispatchException e) {
            // все серверы заняты/недоступны — сразу ошибка клиенту, без 15/30/45с
            resp.sendError(503, e.getMessage());
        } finally {
            if (body != null) body.close();
        }
    }

    private String extractPath(HttpServletRequest req) {
        String uri = req.getRequestURI();
        int i = uri.indexOf("/proxy");
        String path = i >= 0 ? uri.substring(i + "/proxy".length()) : uri;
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