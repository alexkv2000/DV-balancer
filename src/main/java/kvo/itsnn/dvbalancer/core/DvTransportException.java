package kvo.itsnn.dvbalancer.core;

/** Транспортная ошибка (тайм-аут, connect, HTTP 5xx) — можно повторить на другом сервере. */
public class DvTransportException extends RuntimeException {
    public DvTransportException(String message, Throwable cause) { super(message, cause); }
}