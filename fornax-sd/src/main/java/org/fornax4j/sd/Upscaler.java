package org.fornax4j.sd;

import org.fornax4j.Call;
import org.fornax4j.FailableModel;
import org.fornax4j.ModelThread;

import java.awt.image.BufferedImage;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import static java.lang.foreign.ValueLayout.ADDRESS;

/**
 * An in-process image upscaler backed by stable-diffusion.cpp: ESRGAN-family models such as RealESRGAN_x4plus, and
 * compatible MoSR models. The model loads in the constructor and stays resident across calls. Its scale (2x, 4x) is
 * read from the weights.
 *
 * <p>Threads: calls run one at a time, in arrival order, from any thread. {@link #upscale} runs on the calling thread;
 * {@link #upscaleAsync} runs on this upscaler's own platform thread and returns a {@link CompletableFuture}, so a
 * virtual thread awaiting one doesn't pin its carrier. {@link #cancel()}, or cancelling the future, stops an upscale
 * part way, at its next tile: smaller tiles stop sooner. {@link #close()}, safe from any thread and idempotent, stops
 * a pass in progress the same way and waits for it.
 *
 * <pre>{@code
 * try (var up = new Upscaler(esrgan)) {
 *     BufferedImage big = up.upscale(img, 4);
 * }
 * }</pre>
 */
public final class Upscaler implements FailableModel {

    /** stable-diffusion.cpp's default tile edge, in input pixels. */
    public static final int DEFAULT_TILE_SIZE = 128;

    /** The shim's handle (fornax_sd_upscaler), for the load, the passes and the free. */
    private final MemorySegment handle;
    private final int scale;
    private final Breaker breaker = new Breaker();
    private final ModelThread thread;

    public Upscaler(Path model) { this(model, DEFAULT_TILE_SIZE); }

    /**
     * @param tileSize the model runs over tiles of this many input pixels a side; smaller tiles use less GPU memory
     *                 and keep each GPU dispatch short
     */
    public Upscaler(Path model, int tileSize) {
        if (tileSize < 1) throw new IllegalArgumentException("tileSize must be at least 1, was " + tileSize);
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment opt = (MemorySegment) Sd.n().upscaler_opt_create.invokeExact();
            try {
                DiffusionModel.applyAll(opt, Map.of("model_path", model.toAbsolutePath().toString(), "tile_size", tileSize), tmp);
                MemorySegment out = tmp.allocate(ADDRESS);
                // refused on a library whose device was lost: it loads nothing more
                Sd.checkShim((int) Sd.n().upscaler_create.invokeExact(opt, out), "sd_upscaler_create");
                handle = out.get(ADDRESS, 0);
            } finally {
                Sd.n().opt_free.invokeExact(opt);
            }
            MemorySegment upscaler = (MemorySegment) Sd.n().upscaler_of.invokeExact(handle);
            try {
                Sd.watchUpscalerProgress(upscaler);
            } catch (Throwable t) {
                int ignored = (int) Sd.n().upscaler_free.invokeExact(handle);
                throw t;
            }
            scale = (int) Sd.n().upscaler_get_scale.invokeExact(upscaler);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        MemorySegment h = handle;
        var file = model.getFileName();
        thread = new ModelThread(file == null ? "upscaler" : file.toString(), () -> {
            try { breaker.closed((int) Sd.n().upscaler_free.invokeExact(h)); } catch (Throwable t) { throw new RuntimeException(t); }
        }, () -> {
            try { Sd.n().upscaler_cancel.invokeExact((MemorySegment) Sd.n().upscaler_of.invokeExact(h)); } catch (Throwable t) { throw new RuntimeException(t); }
        }, null);
    }

    /**
     * Stops the upscale in progress (from any thread) at its next tile; that call throws a {@link CancellationException}.
     * A call that hasn't started isn't affected: cancel its future instead.
     */
    public void cancel() { thread.cancel(); }

    /** How much one pass enlarges an image: 4 for RealESRGAN_x4plus. */
    public int scale() { return scale; }

    /** One pass of the model: {@link #scale()} times larger. */
    public BufferedImage upscale(BufferedImage image) { return upscale(image, scale); }

    /**
     * Enlarges {@code image} by {@code factor}, which must be a power of the model's scale (4 or 16 for a 4x model):
     * the model runs once per power. The engine refuses results over 16384 pixels a side or 64 megapixels.
     *
     * @throws org.fornax4j.ModelFailedException when a computation in the model failed part-way, in this
     *         pass or an earlier one (a lost device among them): no image is returned, and every later pass fails the
     *         same way ({@link #failed()})
     * @throws CancellationException when {@link #cancel()} stopped it
     */
    public BufferedImage upscale(BufferedImage image, int factor) {
        int repeats = repeats(scale, factor);
        return thread.run(c -> upscaleOn(c, image, repeats));
    }

    /** {@link #upscale(BufferedImage)}, on this upscaler's thread. */
    public CompletableFuture<BufferedImage> upscaleAsync(BufferedImage image) { return upscaleAsync(image, scale); }

    /** {@link #upscale(BufferedImage, int)}, on this upscaler's thread. Cancelling the future stops the upscale. */
    public CompletableFuture<BufferedImage> upscaleAsync(BufferedImage image, int factor) {
        int repeats = repeats(scale, factor);
        return thread.submit(c -> upscaleOn(c, image, repeats));
    }

    private BufferedImage upscaleOn(Call call, BufferedImage image, int repeats) {
        Sd.CALL.set(call);  // so a log sink that throws fails this call rather than printing
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment tensor = DiffusionModel.toTensor(image, tmp);  // first: if it fails there is no opt to leak
            MemorySegment opt = (MemorySegment) Sd.n().upscale_opt_create.invokeExact();
            try {
                DiffusionModel.applyAll(opt, Map.of("repeats", repeats), tmp);
                Sd.check((int) Sd.n().opt_set_tensor.invokeExact(opt, tmp.allocateFrom("image"), tensor), "set image");
                MemorySegment out = tmp.allocate(ADDRESS);
                out.set(ADDRESS, 0, MemorySegment.NULL);
                int status = (int) Sd.n().upscale.invokeExact(handle, opt, out);
                MemorySegment result = out.get(ADDRESS, 0);
                try {
                    DiffusionModel.checkRun(call, status, "sd_upscale", breaker);
                    return DiffusionModel.fromTensor((MemorySegment) Sd.n().result_get_image.invokeExact(result, 0L));
                } finally {
                    if (!result.equals(MemorySegment.NULL)) Sd.n().result_free.invokeExact(result);
                }
            } finally {
                Sd.n().tensor_free.invokeExact(tensor);
                Sd.n().opt_free.invokeExact(opt);
            }
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        finally { Sd.CALL.remove(); }
    }

    /** How many passes of a {@code scale}x model give {@code factor}x; anything else is refused, not approximated. */
    static int repeats(int scale, int factor) {
        if (scale < 2) throw new IllegalStateException("upscaler reports scale " + scale);
        int repeats = 0;
        for (long f = 1; f < factor; f *= scale) repeats++;
        long reached = 1;
        for (int i = 0; i < repeats; i++) reached *= scale;
        if (factor < scale || reached != factor)
            throw new IllegalArgumentException("a " + scale + "x model upscales by powers of " + scale + " (" + scale + ", "
                    + scale * scale + ", ...), not " + factor + "; resize the result for other sizes");
        return repeats;
    }

    /** Stops a pass in progress at its next tile and waits for it, then frees the model. Idempotent, and safe from any thread. */
    @Override public void close() { thread.close(); }

    /** Whether a computation in it failed part-way, so that every pass throws a ModelFailedException. From any thread. */
    @Override public boolean failed() { return breaker.failed(); }

    @Override public String failure() { return breaker.failure(); }

    /** Whether its close kept its memory: the free failed part-way, as on a lost device. */
    @Override public boolean keepsMemory() { return breaker.kept(); }
}
