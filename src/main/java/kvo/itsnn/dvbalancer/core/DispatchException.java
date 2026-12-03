package kvo.itsnn.dvbalancer.core;

/** Все серверы заняты/недоступны, ожидания исчерпаны (или не заданы). */
public class DispatchException extends RuntimeException {
    public DispatchException(String message, Throwable cause) { super(message, cause); }
}