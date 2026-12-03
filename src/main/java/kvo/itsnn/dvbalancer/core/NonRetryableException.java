package kvo.itsnn.dvbalancer.core;

/** Повтор невозможен (тело уже частично отправлено). */
public class NonRetryableException extends RuntimeException {
    public NonRetryableException(String message, Throwable cause) { super(message, cause); }
}