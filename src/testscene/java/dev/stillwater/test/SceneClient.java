package dev.stillwater.test;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.tutorial.TutorialStep;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.item.Items;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.resource.DataConfiguration;
import net.minecraft.server.MinecraftServer;
import net.minecraft.sound.SoundCategory;
import net.minecraft.world.Difficulty;
import net.minecraft.world.GameMode;
import net.minecraft.world.GameRules;
import net.minecraft.world.gen.GeneratorOptions;
import net.minecraft.world.gen.WorldPresets;
import net.minecraft.world.level.LevelInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Development-only screenshot run. This source set is excluded from the release jar. */
public final class SceneClient implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("StillwaterTest");
    private record Shot(String name, double x, double height, double z, float yaw, float pitch, long time) {}

    // Height is measured from the top of the water block to the camera's eye.
    private static final Shot[] SHOTS = {
            new Shot("day", 19, 2.4, -5.8, 81, 15, 8300),
            new Shot("sunset", 16, 1.25, -5.6, 99, 8, 11850),
            new Shot("shallows", 15, 4.8, -11.5, 45, 40, 5800),
            new Shot("underwater", 5, -1.1, -5, 76, -21, 5800),
            new Shot("waterfall", 3.5, 1.9, -14, 72, -1, 8100),
            new Shot("impact", 19.5, 5.8, -13.5, 45, 35, 8300)
    };

    private final boolean verifyLab=Boolean.getBoolean("stillwater.verifyLab");
    private final String worldName = verifyLab ? "Stillwater · 水流试验场" : "Stillwater-" + UUID.randomUUID();
    private volatile MinecraftServer sceneServer;
    private boolean started;
    private int shot;
    private int ticks;
    private int age;
    private FrameWriter recorder;
    private FlowScene flow;
    private volatile int fallingId = -1;
    private int impactTicks;
    private int contact = -1;

    @Override
    public void onInitializeClient() {
        var loader = FabricLoader.getInstance();
        if (!loader.isDevelopmentEnvironment() || !Boolean.getBoolean("stillwater.testscene")) return;
        if (!loader.getGameDir().toAbsolutePath().normalize().endsWith(Path.of("build", "testscene-run"))) {
            throw new IllegalStateException("Screenshots require the isolated build/testscene-run directory");
        }
        var liquid = loader.getGameDir().resolve("liquid.flag");
        if (Files.isRegularFile(liquid)) {
            try { flow = new FlowScene(Files.readString(liquid).trim()); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        } else if (Files.isRegularFile(loader.getGameDir().resolve("record.flag"))) {
            recorder = new FrameWriter(loader.getGameDir().resolve("frames"));
            WorldRenderEvents.END.register(context -> recorder.onFrameRendered());
            ClientLifecycleEvents.CLIENT_STOPPING.register(client -> recorder.close());
        }
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            if (!worldName.equals(server.getSaveProperties().getLevelName())) return;
            if (verifyLab) {
                var w=server.getOverworld();
                if (!w.getBlockState(new net.minecraft.util.math.BlockPos(0,-60,10)).isOf(net.minecraft.block.Blocks.DARK_OAK_DOOR)
                     || !w.getBlockState(new net.minecraft.util.math.BlockPos(42,-55,2)).isOf(net.minecraft.block.Blocks.GLASS)
                     || !w.getBlockState(new net.minecraft.util.math.BlockPos(-44,-60,0)).isOf(net.minecraft.block.Blocks.COBBLESTONE))
                    throw new IllegalStateException("Demo layout missing");
                LOG.info("Verified the saved door, glass and well");
            } else if (flow != null) flow.build(server.getOverworld());
            else new Lake(server.getOverworld()).generate();
            sceneServer = server;
            LOG.info("Lake ready in {}", worldName);
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(MinecraftClient client) {
        if (++age > 12000) throw new IllegalStateException("Screenshot run timed out at " + client.currentScreen);
        if (!client.isFinishedLoading() || client.getOverlay() != null) return;
        if (!started) {
            if (client.world != null || client.getServer() != null) return;
            started = true;
            createScene(client);
            return;
        }
        if (shot >= SHOTS.length || client.player == null || sceneServer == null || client.getServer() != sceneServer) return;
        if (flow!=null && client.currentScreen instanceof dev.stillwater.liquid.LiquidSettingsScreen) {
            flow.panel(client);
            return;
        }
        if (client.currentScreen != null) return;
        if (flow != null) { flow.tick(client, sceneServer); return; }

        Shot pose = SHOTS[shot];
        client.options.hudHidden = true;
        client.mouse.unlockCursor();
        client.getToastManager().clear();
        if (++ticks == 1) {
            var id = client.player.getUuid();
            var server = sceneServer;
            server.execute(() -> {
                var world = server.getOverworld();
                var player = server.getPlayerManager().getPlayer(id);
                if (pose.name.equals("waterfall")) new Lake(world).addWaterfall();
                player.changeGameMode(GameMode.SPECTATOR);
                player.teleport(world, pose.x, Lake.WATER + 1 + pose.height - 1.62, pose.z, pose.yaw, pose.pitch);
                world.setTimeOfDay(pose.time);
            });
            return;
        }
        client.player.setYaw(pose.yaw);
        client.player.setPitch(pose.pitch);
        // Allow time synchronization, chunk upload and the previous frame's draw to finish.
        if (ticks < (shot == 0 || pose.name.equals("waterfall") ? 104 : 38)) return;
        if (ticks < 180 && impactTicks == 0 && !client.worldRenderer.isTerrainRenderComplete()
                && (recorder == null || !recorder.inProgress())) return;
        var output = client.runDirectory.toPath().resolve("screenshots").resolve(pose.name + ".png");
        if (pose.name.equals("impact")) {
            boolean takeStill = dropTest(client);
            if (recorder != null) {
                if (takeStill) recorder.saveNextFrameAs(output);
                if (recorder.record(client, pose.name)) {
                    if (contact < 0 || impactTicks <= contact + 7) {
                        throw new IllegalStateException("No impact captured while recording");
                    }
                    nextShot(client);
                }
                return;
            }
            if (!takeStill) return;
        }
        if (recorder != null && pose.name.equals("waterfall") && !recorder.record(client, pose.name)) return;
        try (var image = ScreenshotRecorder.takeScreenshot(client.getFramebuffer())) {
            Files.createDirectories(output.getParent());
            image.writeTo(output);
            LOG.info("Wrote {} at {} ({} FPS)", output, client.gameRenderer.getCamera().getPos(), client.getCurrentFps());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        nextShot(client);
    }

    private boolean dropTest(MinecraftClient client) {
        // Count from the first settled frame, with or without a recording.
        int elapsed = impactTicks++;
        if (elapsed == 12) {
            var server = sceneServer;
            server.execute(() -> {
                var world = server.getOverworld();
                var stand = new ArmorStandEntity(world, 14.5, Lake.WATER + 4, -8.5);
                stand.setYaw(-135);
                stand.equipStack(EquipmentSlot.HEAD, Items.IRON_HELMET.getDefaultStack());
                stand.equipStack(EquipmentSlot.CHEST, Items.IRON_CHESTPLATE.getDefaultStack());
                if (!world.spawnEntity(stand)) throw new IllegalStateException("Could not spawn armor stand");
                fallingId = stand.getId();
                LOG.info("Dropped armor stand at {} on impact tick {}", stand.getPos(), elapsed);
            });
        }
        if (contact < 0 && fallingId >= 0) {
            var stand = client.world.getEntityById(fallingId);
            if (stand != null && stand.getY() <= Lake.WATER + 8.0 / 9.0) {
                contact = elapsed;
                LOG.info("Armor stand entered water at {} on impact tick {} ({} s)", stand.getPos(), contact, contact / 20.0);
            }
        }
        if (contact < 0 && elapsed > 68) throw new IllegalStateException("Timed out waiting for armor stand entry");
        return contact >= 0 && elapsed == contact + 7;
    }

    private void nextShot(MinecraftClient client) {
        ticks = 0;
        if (++shot == SHOTS.length) client.scheduleStop();
    }

    private void createScene(MinecraftClient client) {
        client.options.pauseOnLostFocus = false;
        client.options.tutorialStep = TutorialStep.NONE;
        client.options.getSoundVolumeOption(SoundCategory.MASTER).setValue(0.0);
        client.options.getViewDistance().setValue(7);
        client.options.getSimulationDistance().setValue(5);
        client.options.getFov().setValue(63);
        client.options.getEnableVsync().setValue(false);
        client.getWindow().setVsync(false);
        client.options.getMaxFps().setValue(240);
        if(verifyLab) {
            client.createIntegratedServerLoader().start("Stillwater-Lab",client::scheduleStop);
            return;
        }
        var rules = new GameRules();
        rules.get(GameRules.DO_MOB_SPAWNING).set(false, null);
        rules.get(GameRules.DO_DAYLIGHT_CYCLE).set(false, null);
        rules.get(GameRules.DO_WEATHER_CYCLE).set(false, null);
        rules.get(GameRules.RANDOM_TICK_SPEED).set(0, null);
        var info = new LevelInfo(worldName, GameMode.CREATIVE, false, Difficulty.PEACEFUL, true,
                rules, DataConfiguration.SAFE_MODE);
        client.createIntegratedServerLoader().createAndStart(worldName, info, new GeneratorOptions(241419L, false, false),
                registries -> registries.get(RegistryKeys.WORLD_PRESET).getOrThrow(WorldPresets.FLAT)
                        .createDimensionsRegistryHolder(), client.currentScreen);
    }
}
