package org.fornax4j;

/** A model wasn't loaded: the part of it that must be in memory is more than the machine has, whatever else is closed. */
public final class ModelTooLargeException extends NotEnoughMemoryException {
    private static final long serialVersionUID = 1L;

    public ModelTooLargeException(String message) { super(message); }
}
