package org.fornax4j;

/** A model wasn't loaded: the part of it that must be in memory is more than is free now ({@link MemoryCheck}). */
public class NotEnoughMemoryException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public NotEnoughMemoryException(String message) { super(message); }
}
