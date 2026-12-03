package kvo.itsnn.dvbalancer.store;

/**
 * Не удалось записать результат обработки в БД (нет соединения, истекли ретраи
 * deadlock'ов и т.п.). Корневая причина — в cause (обычно SQLException).
 */
public class DvStoreException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DvStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}