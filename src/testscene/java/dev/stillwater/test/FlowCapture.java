package dev.stillwater.test;

import dev.stillwater.liquid.LiquidController;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import org.lwjgl.BufferUtils;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.lwjgl.opengl.GL30.*;

/** Test-only capture of the game framebuffer. Flip vertically when encoding. */
final class FlowCapture {
    private final ExecutorService writer=Executors.newSingleThreadExecutor();
    private final ArrayBlockingQueue<ByteBuffer> free=new ArrayBlockingQueue<>(8);
    private final Supplier<String> shot;
    private String active;
    private FileChannel file;
    private int frames,duplicates;
    private volatile IOException failure;

    FlowCapture(Supplier<String> shot) {
        this.shot=shot;
        WorldRenderEvents.END.register(context -> frame());
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> close());
    }
    private void frame() {
        if(failure!=null) throw new UncheckedIOException(failure);
        var v=LiquidController.current();
        if(v==null || v.gpu()==null || v.seconds()==0) return;
        var client=MinecraftClient.getInstance();
        var src=client.getFramebuffer();
        int expected=(int)Math.floor(v.seconds()*30);
        try {
            if(!shot.get().equals(active)){
                if(active==null) {
                    for(int i=0;i<8;i++) free.add(BufferUtils.createByteBuffer(src.textureWidth*src.textureHeight*4));
                } else endScene();
                active=shot.get();
                var dir=client.runDirectory.toPath().resolve("captures");
                Files.createDirectories(dir);
                file=FileChannel.open(dir.resolve(active+".rgba"),StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING);
                frames=duplicates=0;
            }
            if(expected<frames) return;
            ByteBuffer target=free.take();
            int saved=glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            glBindFramebuffer(GL_READ_FRAMEBUFFER,src.fbo);
            glReadPixels(0,0,src.textureWidth,src.textureHeight,GL_RGBA,GL_UNSIGNED_BYTE,target.clear());
            glBindFramebuffer(GL_READ_FRAMEBUFFER,saved);
            int copies=1+expected-frames;
            frames+=copies;
            duplicates+=copies-1;
            FileChannel destination=file;
            writer.execute(()->{
                try {
                    for(int i=0;i<copies;i++) {
                        target.rewind();
                        while(target.hasRemaining()) destination.write(target);
                    }
                } catch(IOException ex){failure=ex;}
                finally {free.add(target);}
            });
        } catch(IOException ex){throw new UncheckedIOException(ex);}
        catch(InterruptedException ex){Thread.currentThread().interrupt();throw new IllegalStateException(ex);}
    }
    private void endScene(){
        if(file==null)return;
        var dest=file;
        writer.execute(()->{try {dest.close();} catch(IOException ex){failure=ex;}});
        LoggerFactory.getLogger("StillwaterTest").info("Captured {} {} frames ({} repeats)",active,frames,duplicates);
    }
    private void close() {
        endScene();
        writer.shutdown();
        try {if(!writer.awaitTermination(90,TimeUnit.SECONDS))throw new IllegalStateException("Capture timeout");}
        catch(InterruptedException ex){Thread.currentThread().interrupt();}
        if(failure!=null) throw new UncheckedIOException(failure);
    }
}
