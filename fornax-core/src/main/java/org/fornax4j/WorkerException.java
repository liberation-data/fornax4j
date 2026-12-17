package org.fornax4j;

/**
 * An exception from a {@link Worker}'s service whose class isn't one this JVM rebuilds as itself: the JDK's common
 * unchecked exceptions, Fornax's own and those an engine module adds ({@link Worker#rebuilds}) are; any other arrives
 * as this, naming its class. Its message is the class's name and the worker's message, as {@link Throwable#toString}
 * would give them; it carries the worker's stack trace and causes, as a rebuilt one does. An error the worker's service
 * throws ({@link UnsatisfiedLinkError}, say) arrives as this too, with the error, rebuilt where it is one of the JDK's
 * common errors, as its cause.
 */
public final class WorkerException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String className;

    /**
     * @param className the class of the worker's exception
     * @param message   its message, or null
     */
    public WorkerException(String className, String message) {
        super(className + (message == null ? "" : ": " + message));
        this.className = className;
    }

    /** The name of the worker's exception's class, which wasn't loaded here. */
    public String className() { return className; }
}
