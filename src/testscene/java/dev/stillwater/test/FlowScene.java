package dev.stillwater.test;

import dev.stillwater.liquid.LiquidController;
import dev.stillwater.liquid.ParticleVolume;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.item.Items;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.Random;

/** Development-only mechanisms matching the bucket, door, glass and well reference tests. */
final class FlowScene {
    private static final int Y=-60;
    private static final int GLASS=42, WELL=-42;
    private static final int FLAGS=Block.NOTIFY_LISTENERS | Block.FORCE_STATE;
    private static final BlockPos DOOR = new BlockPos(0,Y,10);
    private static final double[][] SHOTS={
            {.38,1.15,2.6,4.55,5.65,6.42,6.98,8.35,9.8},
            {.85,1.48,1.82,2.36,3.5,5.3,7.7,9.35,11.0},
            {.8,1.4,1.72,2.05,2.61,3.6}
    };
    private static final String[] NAMES={"basin","glass","well"};
    private int scene, shot, ticks;
    private int panelTicks;
    private boolean started, opened, moved;
    private final boolean all;
    private final boolean movie;
    private final boolean still;
    private final int terrace;
    private final int cascade;
    private final boolean captureFalls;
    private static final double[] FALL_SHOTS={.7,1.05,1.36,1.72,2.15,3.35,4.85,5.98,6.65,8.4};
    private static final double[] FIELD_SHOTS={.85,2.4,4.6,6,8,10,12,12.1,12.2,12.3,12.4,12.5,12.6,12.7,12.8,12.9,13,15};
    private final FluidBenchmark benchmark;
    private float yaw, pitch;

    FlowScene(String choice) {
        cascade=choice.startsWith("cascade") ? Integer.parseInt(choice.replace("movie","").substring(7)) : 0;
        captureFalls=cascade>0 && choice.endsWith("movie");
        if(captureFalls) new FlowCapture(()->"cascade");
        terrace=choice.startsWith("terrace") ? Integer.parseInt(choice.substring(7)) : 0;
        movie=choice.equals("movie");
        still=choice.equals("still");
        all = choice.equals("all") || movie;
        if(movie) new FlowCapture(()->NAMES[scene]);
        benchmark = choice.contains("bench") ? new FluidBenchmark(choice) : null;
        scene = switch (choice) { case "glass" -> 1; case "well" -> 2; default -> 0; };
    }

    private static void set(ServerWorld w, int x, int y, int z, Block block) {
        w.setBlockState(new BlockPos(x,Y+y,z),block.getDefaultState(),FLAGS);
    }

    void build(ServerWorld w) {
        if(cascade>0) {
            // One ordinary pour, three sharp drops and an open apron. No scripted impulses.
            for(int z=-14;z<15;z++) for(int x=-20;x<=20;x++){
                int h=z<1?3:z<3?2:z<5?1:0;
                boolean bank=z==-5 && Math.abs(x)<=3 || z>=-5 && z<1 && Math.abs(x)==3;
                for(int y=0;y<h;y++) set(w,x,y,z,y==h-1?Blocks.GRASS_BLOCK:Blocks.DIRT);
                if(bank) for(int y=h;y<h+2;y++) set(w,x,y,z,Blocks.STONE_BRICKS);
                if(z>=1 && z<10 && Math.abs(x)==6) set(w,x,h,z,Blocks.STONE_BRICKS);
                if(Math.abs(x)>6 && Math.floorMod(x*53+z*21,13)==0) set(w,x,h,z,Blocks.SHORT_GRASS);
            }
            w.setSpawnPos(new BlockPos(0,Y+2,12),180);
            return;
        }
        if(terrace>0) {
            var random=new Random(27);
            for(int z=-28;z<=18;z++) for(int x=-25;x<=25;x++){
                int h=(z<=3+Math.floorDiv(x,5) ? 1 : 0)+(z<-8+Math.floorDiv(x,4) ? 1 : 0);
                for(int y=0;y<h;y++) set(w,x,y,z,y==h-1?Blocks.GRASS_BLOCK:Blocks.DIRT);
                if(random.nextInt(24)==0 && x*x+z*z>4) set(w,x,h,z,Blocks.SHORT_GRASS);
            }
            w.setSpawnPos(new BlockPos(0,Y+2,13),180);
            return;
        }
        for (int z=-1; z<=10; z++) for (int x=-6; x<=6; x++)
            if (x==-6 || x==6 || z==-1 || z==10)
                for (int y=0;y<3;y++) set(w,x,y,z,Blocks.OAK_PLANKS);
        var door = Blocks.DARK_OAK_DOOR.getDefaultState().with(DoorBlock.FACING, Direction.NORTH);
        w.setBlockState(DOOR,door,FLAGS);
        w.setBlockState(DOOR.up(),door.with(DoorBlock.HALF, DoubleBlockHalf.UPPER),FLAGS);
        tank(w,GLASS-2,4,-2,5,4,5,Blocks.GLASS);
        tank(w,GLASS-2,1,2,5,3,5,Blocks.GLASS);
        for (int x=GLASS-9; x<=GLASS+9; x++) for(int z=-6; z<=11; z++)
            if (x==GLASS-9 || x==GLASS+9 || z==-6 || z==11) set(w,x,0,z,Blocks.STONE);
        tank(w,WELL-2,-2,-2,4,4,4,Blocks.COBBLESTONE);
        for(int x=WELL-1; x<=WELL; x++) for (int z=-1; z<=0; z++) set(w,x,-1,z,Blocks.AIR);
        for(int x=WELL-3;x<WELL+3;x++) for(int z=-3;z<3;z++) {
            if(x==WELL-3 || x==WELL+2 || z==-3 || z==2) set(w,x,0,z,Blocks.COBBLESTONE);
            if((x==WELL-2 || x==WELL+1) && (z==-2 || z==1))
                for(int y=2;y<4;y++) set(w,x,y,z,Blocks.OAK_FENCE);
        }
        for(int x=WELL-9;x<=WELL+8;x++) for(int z=-8;z<=8;z++)
            if (x==WELL-9 || x==WELL+8 || z==-8 || z==8) set(w,x,0,z,Blocks.STONE);
        // Landscape outside the test enclosures.
        var random = new Random(70);
        for (int i=0;i<115;i++) {
            int x=random.nextInt(128)-64, z=random.nextInt(57)-27;
            if(z>=-10 && z<=20) continue;
            int height=4+random.nextInt(6);
            for (int y=0;y<height;y++) set(w,x,y,z,Blocks.OAK_LOG);
            for (int k=-2;k<=2;k++) for (int j=-2;j<=2;j++)
                for (int m=-2;m<=1;m++) if (k*k+j*j+m*m<7 && (k!=0 || j!=0 || m>=0))
                    set(w,x+k,height+m,z+j,Blocks.OAK_LEAVES);
        }
        w.setSpawnPos(new BlockPos(0,Y,15),180);
    }

    private static void tank(ServerWorld w, int px, int py, int pz, int sx,int sy,int sz,Block block) {
        for(int y=0;y<sy;y++) for(int x=0;x<sx;x++) for(int z=0;z<sz;z++)
            if (x==0 || x==sx-1 || z==0 || z==sz-1 || y==0) set(w,px+x,py+y,pz+z,block);
    }

    void panel(MinecraftClient c) {
        if(++panelTicks!=7) return;
        var path=c.runDirectory.toPath().resolve("screenshots/settings.png");
        try(var image=ScreenshotRecorder.takeScreenshot(c.getFramebuffer())) {
            Files.createDirectories(path.getParent());
            image.writeTo(path);
        } catch (IOException ex) { throw new UncheckedIOException(ex); }
        LoggerFactory.getLogger("StillwaterTest").info("F7 settings opened");
        c.currentScreen.close();
    }

    private void camera(MinecraftClient c, MinecraftServer server, double x,double y,double z,
                        double tx,double ty,double tz,boolean creative) {
        yaw=(float)Math.toDegrees(Math.atan2(x-tx,tz-z));
        pitch=(float)Math.toDegrees(Math.atan2(y-ty,Math.hypot(x-tx,z-tz)));
        var id=c.player.getUuid();
        server.execute(()->{
            var p=server.getPlayerManager().getPlayer(id);
            p.changeGameMode(creative?GameMode.CREATIVE:GameMode.SPECTATOR);
            if (creative) p.getInventory().setStack(0,Items.WATER_BUCKET.getDefaultStack());
            p.teleport(server.getOverworld(),x,Y+y-1.62,z,yaw,pitch);
            server.getOverworld().setTimeOfDay(6100);
        });
    }

    private static void checkCommands(){
        var dispatcher=ClientCommandManager.getActiveDispatcher();
        if(dispatcher==null) throw new IllegalStateException("No active client dispatcher");
        var water=dispatcher.getRoot().getChild("water");
        if(water==null || water.getCommand()==null || dispatcher.getRoot().getChild("stillwater")!=null)
            throw new IllegalStateException("Wrong water command root");
        for(String sub:"settings clear stats stop pause resume speed bucket pour cube impact".split(" "))
            if(water.getChild(sub)==null) throw new IllegalStateException("Missing /water "+sub);
        LoggerFactory.getLogger("StillwaterTest").info("Verified /water and all 11 subcommands");
    }

    void tick(MinecraftClient c, MinecraftServer server) {
        c.options.hudHidden=true;
        c.mouse.unlockCursor();
        c.getToastManager().clear();
        if (++ticks==1) {
            if (cascade>0) camera(c,server,4.25,3.04,9.25,.2,1.43,3.75,false);
            else if (terrace>0) camera(c,server,6.1,9.7,12.5,.5,.55,2.4,false);
            else if (still || benchmark!=null && benchmark.near()) camera(c,server,.5,1.66,7.45,.5,.48,3.15,false);
            else if (benchmark!=null) camera(c,server,4.2,7.7,11.45,.5,.65,4.1,false);
            else if (scene==0) camera(c,server,.5,1.62,4.6,.5,1.24,-.5,true);
            if (scene==1) camera(c,server,GLASS+5.6,7.5,9.95,GLASS+.5,4.05,3.4,false);
            if (scene==2) camera(c,server,WELL+3,3.1,12,WELL,5.55,0,false);
            return;
        }
        c.player.setYaw(yaw);
        c.player.setPitch(pitch);
        if (ticks < 80 || !started && ticks < 200 && !c.worldRenderer.isTerrainRenderComplete()) return;
        if (benchmark!=null) { started=true; benchmark.tick(c); return; }
        if (!started) {
            started=true;
            checkCommands();
            if (cascade>0) {
                dev.stillwater.liquid.LiquidSettings.configure(false,cascade,1638400,72);
                LiquidController.pour(c.world,new Vec3d(.5,Y+4.28,-1.5),72);
            } else if (terrace>0) {
                dev.stillwater.liquid.LiquidSettings.configure(false,terrace,1638400,72);
                LiquidController.pour(c.world,new Vec3d(.5,Y+2.28,.5),72);
            } else if (still) {
                LiquidController.fill(c.world,new Vec3d(-5,Y,0),11,.65f,10);
            } else if (scene==0) {
                // Exercise the real right-click handler, not a privileged test inlet.
                KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(c.options.useKey.getBoundKeyTranslationKey()));
            } else if (scene==1) LiquidController.fill(c.world,new Vec3d(GLASS-1,Y+5,-1),3,2.96f,3);
            else LiquidController.fill(c.world,new Vec3d(WELL-1,Y-1,-1),2,2.84f,2);
            return;
        }
        ParticleVolume v = LiquidController.current();
        if (v == null) {
            if (ticks>220) throw new IllegalStateException("Bucket did not start local particles: "+c.crosshairTarget);
            return;
        }
        double t = v.seconds();
        if(captureFalls) {
            if(t>=8.4) c.scheduleStop();
            return;
        }
        if(terrace>0 || cascade>0) {
            double[] times=cascade>0?FALL_SHOTS:FIELD_SHOTS;
            if(t<times[shot]) return;
            String prefix=cascade>0?"cascade-"+cascade:"field-"+terrace;
            var path=c.runDirectory.toPath().resolve("screenshots/"+prefix+"-"+shot+".png");
            try(var image=ScreenshotRecorder.takeScreenshot(c.getFramebuffer())) {
                Files.createDirectories(path.getParent());
                image.writeTo(path);
            } catch(IOException ex) { throw new UncheckedIOException(ex); }
            LoggerFactory.getLogger("StillwaterTest").info("{} {} time={} size={} lost={} fps={}",prefix,shot,t,v.size(),v.escaped(),c.getCurrentFps());
            if(++shot==times.length) c.scheduleStop();
            return;
        }
        if (still) {
            if(t<3+shot*.085) return;
            var target=c.runDirectory.toPath().resolve("screenshots").resolve("still-"+shot+".png");
            try(var image=ScreenshotRecorder.takeScreenshot(c.getFramebuffer())){
                Files.createDirectories(target.getParent());
                image.writeTo(target);
            } catch(IOException ex) { throw new UncheckedIOException(ex); }
            if(++shot>=16) c.scheduleStop();
            return;
        }
        if (scene==0 && !moved && t>(movie?1.68:.62)) {
            moved=true;
            camera(c,server,4.1,7.4,11.15,.5,.7,4.55,false);
        }
        if (scene==0 && moved && t>5.02 && pitch>30) {
            camera(c,server,3.35,2.35,15.6,.5,.61,11.65,false);
        }
        if (!opened && t>(scene==0?6.1:1.2)) {
            opened=true;
            if (scene==0) server.execute(()->{
                var w=server.getOverworld();
                ((DoorBlock)Blocks.DARK_OAK_DOOR).setOpen(null,w,w.getBlockState(DOOR),DOOR,true);
            });
            if (scene==1) server.execute(()->{
                var w=server.getOverworld();
                set(w,GLASS,5,2,Blocks.AIR);
            });
            // Use the real explosion packet in the integration test and keep
            // the isolated scene intact. Capture mode uses a repeatable pulse.
            if (scene==2 && movie) LiquidController.impact(new Vec3d(WELL,Y,0),22,5.5f);
            if (scene==2 && !movie) server.execute(() -> server.getOverworld().createExplosion(
                    null,WELL,Y,0,4,net.minecraft.world.World.ExplosionSourceType.NONE));
        }
        if (t < SHOTS[scene][shot]) return;
        var path=c.runDirectory.toPath().resolve("screenshots").resolve(NAMES[scene]+"-"+shot+".png");
        if(!movie) try (var image=ScreenshotRecorder.takeScreenshot(c.getFramebuffer())) {
            Files.createDirectories(path.getParent());
            image.writeTo(path);
        } catch (IOException ex) { throw new UncheckedIOException(ex); }
        LoggerFactory.getLogger("StillwaterTest").info("{} frame {} t={} p={} lost={} step={}us fps={}",
                NAMES[scene],shot,t,v.size(),v.escaped(),v.stepMicros(),c.getCurrentFps());
        if(!movie && scene==0 && shot==2) KeyBinding.onKeyPressed(InputUtil.fromTranslationKey("key.keyboard.f7"));
        if (++shot>=SHOTS[scene].length) {
            LiquidController.clear();
            if (!all || ++scene>=SHOTS.length) c.scheduleStop();
            ticks=shot=0;
            started=opened=moved=false;
        }
    }
}
