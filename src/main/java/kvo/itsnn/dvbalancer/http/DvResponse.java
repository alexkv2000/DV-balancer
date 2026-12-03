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

    /**
     * Закрытие «тихое» и безотказное: close() вызывают при сбросе ответа, когда
     * результат операции уже определён, а первичная ошибка (если была) уже
     * залогирована тем, кто её поймал. Сбой закрытия ненужного тела ничего
     * не меняет — глотаем молча.
     */
    @Override
    public void close() {
        try {
            body.close();
        } catch (IOException ignored) {
            // намеренно пусто: контракт метода — см. javadoc
        }
    }
}