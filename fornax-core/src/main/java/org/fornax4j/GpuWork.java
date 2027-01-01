package org.fornax4j;

import org.fornax4j.gpu.GpuGate;

/**
 * A model whose engine calls yield to more urgent GPU work ({@link GpuGate}): {@link InProcessProvider} binds the
 * call's turn to it while the call runs, and its engine's yield points ({@link Call#checkpoint()}) park there. The turn
 * is bound to the model, not to a thread, because the native work often runs on the model's own thread
 * ({@link ModelThread}), not the caller's (a {@link SingleModelEngine}'s run may be on either); that is safe because the
 * pool lends a model to one call at a time. It also says whether its engine
 * is on the GPU at all ({@link #onGpu}); a model that isn't a {@code GpuWork} is taken to be on it. A model whose
 * engine has no yield points implements only {@link #onGpu}: its calls hold their turn throughout.
 */
public interface GpuWork {
    /**
     * Binds the turn of the call now using this model; null unbinds it. Its model thread's {@link ModelThread#bindTurn};
     * nothing for a model whose engine has no yield points.
     */
    default void bindTurn(GpuGate.Turn turn) {}

    /**
     * Whether its engine computes on the GPU. A model on the CPU (a CPU build, {@code fornax.backend=cpu}, or one loaded
     * to run there) takes no turn: its work doesn't contend for the GPU, so it neither waits for live work nor holds
     * batch work back.
     */
    default boolean onGpu() { return true; }

    /**
     * Whether it runs on the CPU, as a model's listing says it ({@code runs_on}, #1436): a CPU build's, a CPU-light
     * model's loaded on the CPU on a machine with no GPU, and one the CPU was allowed for there. By default, not
     * {@link #onGpu}, or a GPU build of this JVM's natives let run on the CPU ({@code fornax.allowCpu}).
     */
    default boolean onCpu() { return NativesLatch.JVM.onCpu(this); }
}
