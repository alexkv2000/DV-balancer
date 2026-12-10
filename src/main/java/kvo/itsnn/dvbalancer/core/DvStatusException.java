package kvo.itsnn.dvbalancer.core;

import kvo.itsnn.dvbalancer.http.DvResponse;
import lombok.Getter;

import java.io.Serial;

/**
 * Сервер DV ОТВЕТИЛ, но не 2xx (404 «путь не обслуживается», 500 и т.д.).
 * Ответ сохранён в исключении: если плохо на всех серверах, Dispatcher вернёт
 * последний ответ клиенту, а не синтетический 503. Стрим тела обязан закрыть
 * тот, кто забрал ответ.
 */
public class DvStatusException extends DvTransportException {
    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * DvResponse держит открытый стрим тела — физически непереносим через
     * сериализацию. Исключения в этом проекте сериализуются только если бы
     * ушли за пределы JVM (RMI/JMS/кластер сессий) — этого нет, поле transient.
     */
    @Getter
    private final transient DvResponse response;

    public DvStatusException(String message, DvResponse response) {
        super(message, null);
        this.response = response;
    }

    /** Вычисляемый: статус живёт в response, поля status нет — Lombok неприменим. */
    public int getStatus() { return response.status(); }
}