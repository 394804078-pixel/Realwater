package dev.stillwater.test;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.ScreenshotRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;

/** Capture once per 20 Hz client tick. Only the GPU readback must be done on the render thread. */
final class FrameWriter implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger("StillwaterTest");
    private static final int COUNT = 80;
    private final Path root;
    private final ExecutorService writers = Executors.newFixedThreadPool(3);
    // Limit pending native buffers as well as the number of concurrent encoders.
    private final Semaphore slots = new Semaphore(68);
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private boolean fresh;
    private int index;
    private int deferred;
    private Path pendingStill;

    FrameWriter(Path root) {
        this.root = root;
    }

    void onFrameRendered() {
        fresh = true;
    }

    boolean inProgress() {
        return index != 0;
    }

    void saveNextFrameAs(Path path) {
        pendingStill = path;
    }

    boolean record(MinecraftClient client, String name) {
        checkFailure();
        // A delayed render loop may process several ticks with the same framebuffer.
        if (!fresh || !slots.tryAcquire()) {
            deferred++;
            return false;
        }
        fresh = false;
        var file = root.resolve(name).resolve(String.format(Locale.ROOT, "%03d.png", index));
        var still = pendingStill;
        pendingStill = null;
        var image = ScreenshotRecorder.takeScreenshot(client.getFramebuffer());
        try {
            writers.execute(() -> {
                try (image) {
                    Files.createDirectories(file.getParent());
                    image.writeTo(file);
                    if (still != null) {
                        Files.copy(file, still, StandardCopyOption.REPLACE_EXISTING);
                        LOG.info("Saved {} from {}", still, file);
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                } finally {
                    slots.release();
                }
            });
        } catch (RuntimeException e) {
            image.close();
            slots.release();
            throw e;
        }
        if (++index < COUNT) return false;
        LOG.info("Recorded {} frames for {} ({} deferred ticks)", index, name, deferred);
        index = 0;
        deferred = 0;
        return true;
    }

    private void checkFailure() {
        var error = failure.get();
        if (error instanceof IOException io) throw new UncheckedIOException(io);
        if (error != null) throw new IllegalStateException("Cannot save video frames", error);
    }

    @Override
    public void close() {
        writers.close(); // Java 21 waits for all accepted jobs before returning.
        checkFailure();
    }
}
