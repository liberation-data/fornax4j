package org.liberationdata.fornax;

/**
 * A model that is there but that the lookup won't give for this call ({@link LocalModels#find} or the lease): a name
 * of another kind (a speech model named for chat), a file that isn't a GGUF, a set named by path. The in-process
 * providers ({@link InProcessProvider}) throw it, so a caller that maps failures to a request's fields (a server: a 400
 * on {@code model}) can tell it from a fault in the request's other fields, which is a plain
 * {@link IllegalArgumentException}, and from a name that names nothing here, an {@link UnknownModelException} (a 404).
 * A caller that only wants "bad input" still catches it as an {@code IllegalArgumentException}. A fornax-api
 * {@link org.liberationdata.fornax.api.ModelRefusedException}, so that fornax-api's callers get the same type
 * in-process as from a server's 400 on {@code model}.
 */
public class ModelRefusedException extends org.liberationdata.fornax.api.ModelRefusedException {
    private static final long serialVersionUID = 1L;

    /** The lookup's refusal, with its message: it names the model and what to use instead. */
    public ModelRefusedException(IllegalArgumentException refusal) { super(refusal.getMessage(), refusal); }
}
