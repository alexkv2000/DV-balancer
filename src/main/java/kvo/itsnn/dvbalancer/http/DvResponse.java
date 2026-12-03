package kvo.itsnn.dvbalancer.http;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;

/**
 * Ответ DV + имя сервера, обработавшего запрос: из заголовка x-dv-server (если DV его
 * прислал), иначе имя из конфигурации. Тело — стрим: вызывающий ОБЯЗАН закрыть.
 */
public record DvResponse(String server, int status, Map<String, List<String>> headers, InputStream body)
        implements Closeable {
    @Override
    public void close() {
        try { body.close(); } catch (IOException ignored) { }
    }
}