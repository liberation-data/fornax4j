package org.fornax4j;

/**
 * A model whose engine calls yield to more urgent GPU work ({@link GpuGate}): {@link InProcessProvider} binds the
 * call's turn to it while the call runs, and its engine's yield points ({@link Call#checkpoint()}) park there. The turn
 * is bound to the model, not to a thread, because the native work runs on the model's own thread ({@link ModelThread}),
 * not the caller's; that is safe because the pool lends a model to one call at a time.
 */
public interface GpuWork {
    /** Binds the turn of the call now using this model; null unbinds it. Its model thread's {@link ModelThread#bindTurn}. */
    void bindTurn(GpuGate.Turn turn);
}
