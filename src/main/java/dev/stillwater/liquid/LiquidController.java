package dev.stillwater.liquid;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import dev.stillwater.Stillwater;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.Items;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.slf4j.LoggerFactory;

import java.util.Locale;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;
import static dev.stillwater.liquid.CollisionField.*;

/** Client-only fluid tools. They never edit blocks or inventory on the server. */
public final class LiquidController {
    private static ParticleVolume volume;
    private static boolean paused, latch;
    private static float speed = 1;

    private LiquidController() {}

    public static void clear() {
        if (volume != null) volume.close();
        volume = null;
        LiquidSettings.forgetVolume();
        paused = false;
        latch = false;
    }

    public static ParticleVolume current() { return volume; }

    private static ParticleVolume open(ClientWorld world, Vec3d p, float blocks) {
        if (volume == null || !volume.contains(p, 1.5f)
                || volume.size()==0 && volume.remaining()==0 && volume.seconds()>.25) {
            boolean replacing = volume != null && volume.size() > 0;
            clear();
            volume = new ParticleVolume(world, BlockPos.ofFloored(p).add(-W/2, -9, -L/2), blocks);
            if (replacing) message("moved");
        } else {
            volume.updateTerrain(world);
        }
        paused = false;
        return volume;
    }

    public static void pour(ClientWorld world, Vec3d point, float amount) {
        open(world, point, amount).pour(point, amount);
    }

    public static void fill(ClientWorld world, Vec3d min, float width, float height, float length) {
        var middle = min.add(.5*width, .5*height, .5*length);
        open(world, middle, width*height*length).fill(min, width, height, length);
    }

    public static void impact(Vec3d position, float strength, float radius) {
        if (volume != null && volume.contains(position, 0)) volume.blow(position, strength, radius);
    }

    public static void explosion(double x, double y, double z, float power) {
        if (!Stillwater.enabled() || volume == null) return;
        var world = MinecraftClient.getInstance().world;
        if (world != null) volume.updateTerrain(world);
        impact(new Vec3d(x, y, z), Math.clamp(power*5.6f, 5f, 30f), Math.max(2f, power*1.4f));
    }

    public static ParticleVolume frame(MinecraftClient client) {
        if (client.world == null) return null;
        if (volume==null) {
            if(!client.isPaused() && client.currentScreen==null) LiquidSettings.idleFrame();
            return null;
        }
        try {
            volume.advance(paused || !Stillwater.enabled() || client.isPaused() || client.world.getTickManager().isFrozen(), speed);
        } catch (RuntimeException ex) {
            LoggerFactory.getLogger("Stillwater").error("Stopped local liquid simulation", ex);
            clear();
            message("failure");
        }
        return volume;
    }

    private static int message(String key, Object... args) {
        var player = MinecraftClient.getInstance().player;
        if (player != null) player.sendMessage(Text.translatable("stillwater.liquid." + key, args), true);
        return 1;
    }

    private static Vec3d outlet(BlockHitResult hit) {
        var side = hit.getSide();
        var p = Vec3d.ofCenter(hit.getBlockPos().offset(side));
        return side == Direction.UP ? p.add(0, .78, 0) : p;
    }

    /** Return true only for simulated bucket actions in a local creative world. */
    public static boolean bucket(MinecraftClient client) {
        var player = client.player;
        if (!Stillwater.enabled() || player == null || client.world == null || client.interactionManager == null
                || !client.isInSingleplayer() || !player.isCreative() || player.isSneaking() || player.isRiding()
                || client.interactionManager.isBreakingBlock() || player.isUsingItem()) return false;
        var held = player.getMainHandStack();
        boolean pour = held.isOf(Items.WATER_BUCKET);
        if (!pour && !held.isOf(Items.BUCKET)) return false;
        if (latch) return true;
        if (client.crosshairTarget instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
            var state = client.world.getBlockState(hit.getBlockPos());
            if (state.getBlock() instanceof DoorBlock || state.getBlock() instanceof TrapdoorBlock
                    || state.getBlock() instanceof FenceGateBlock || state.hasBlockEntity()) return false;
        }
        if (pour) {
            if (!(client.crosshairTarget instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return false;
            Vec3d point = outlet(hit);
            if (volume != null && volume.contains(point,1.5f) && volume.size() >= volume.limit()-1) {
                message("limit");
                return true;
            }
            if (!client.world.getBlockState(BlockPos.ofFloored(point)).getCollisionShape(client.world,
                    BlockPos.ofFloored(point)).isEmpty()) point = Vec3d.ofCenter(hit.getBlockPos().offset(hit.getSide()));
            pour(client.world, point, LiquidSettings.dose);
        } else {
            if (volume == null) return false;
            double reach = player.getBlockInteractionRange();
            if (client.crosshairTarget != null && client.crosshairTarget.getType() == HitResult.Type.BLOCK)
                reach = Math.min(reach, client.crosshairTarget.getPos().distanceTo(player.getEyePos()) + .25);
            if (!volume.scoop(player.getEyePos(), player.getRotationVec(1f), reach)) return false;
        }
        latch = true;
        player.swingHand(Hand.MAIN_HAND);
        player.playSound(pour ? SoundEvents.ITEM_BUCKET_EMPTY : SoundEvents.ITEM_BUCKET_FILL, 1, 1);
        return true;
    }

    private static int create(boolean cube, int size) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null || client.player == null || !Stillwater.enabled()) return message("disabled");
        HitResult result = client.player.raycast(32, 1, false);
        if (!(result instanceof BlockHitResult hit) || result.getType() != HitResult.Type.BLOCK) return message("aim");
        if (cube) {
            Vec3d base = Vec3d.ofCenter(hit.getBlockPos().offset(hit.getSide())).add(-.5*size, -.5, -.5*size);
            fill(client.world, base, size, size, size);
        } else pour(client.world, outlet(hit), size);
        return message("started");
    }

    private static int burst(int strength) {
        var player = MinecraftClient.getInstance().player;
        if (volume == null || player == null) return message("empty");
        var hit = player.raycast(32, 1, false);
        if (hit.getType() != HitResult.Type.BLOCK) return message("aim");
        impact(hit.getPos(), strength, 5.5f);
        return 1;
    }

    private static int stats() {
        ParticleVolume s = volume;
        if (s == null) return message("empty");
        return message("stats", s.size(), String.format(Locale.ROOT, "%.1f", s.size()/(double)s.perCube()),
                String.format(Locale.ROOT, "%.1f", s.stepMicros()/1000.), Math.round(100*speed));
    }

    public static void register() {
        LiquidSettings.load();
        var settings=net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper.registerKeyBinding(
                new net.minecraft.client.option.KeyBinding("key.stillwater.settings",
                        org.lwjgl.glfw.GLFW.GLFW_KEY_F7,"key.categories.misc"));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (settings.wasPressed()) if (client.currentScreen==null)
                client.setScreen(new LiquidSettingsScreen());
            if (!client.options.useKey.isPressed()) latch = false;
        });
        ClientTickEvents.END_WORLD_TICK.register(world -> {
            if (volume != null && Stillwater.enabled() && !paused) volume.updateWorld(world);
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) ->
            dispatcher.register(literal("water")
                .executes(c -> message("help"))
                .then(literal("settings").executes(c -> {
                    MinecraftClient client=MinecraftClient.getInstance();
                    client.send(() -> client.setScreen(new LiquidSettingsScreen()));
                    return 1;
                }))
                .then(literal("clear").executes(c -> { clear(); return message("clear"); }))
                .then(literal("stats").executes(c -> stats()))
                .then(literal("stop").executes(c -> { if (volume != null) volume.stop(); return message("stopped"); }))
                .then(literal("pause").executes(c -> { paused = true; return message("paused"); }))
                .then(literal("resume").executes(c -> { paused = false; return message("resumed"); }))
                .then(literal("speed").then(argument("percent", IntegerArgumentType.integer(10, 100)).executes(c -> {
                    speed = IntegerArgumentType.getInteger(c, "percent") / 100f;
                    return message("speed", Math.round(100*speed));
                })))
                .then(literal("bucket").then(argument("volume", IntegerArgumentType.integer(1, 150)).executes(c -> {
                    LiquidSettings.dose = IntegerArgumentType.getInteger(c, "volume");
                    LiquidSettings.save();
                    return message("bucket",LiquidSettings.dose);
                })))
                .then(literal("pour").executes(c -> create(false,LiquidSettings.dose))
                    .then(argument("volume", IntegerArgumentType.integer(1, 150))
                        .executes(c -> create(false,IntegerArgumentType.getInteger(c, "volume")))))
                .then(literal("cube").executes(c -> create(true, 3))
                    .then(argument("side", IntegerArgumentType.integer(1, 5))
                        .executes(c -> create(true,IntegerArgumentType.getInteger(c, "side")))))
                .then(literal("impact").executes(c -> burst(22))
                    .then(argument("strength", IntegerArgumentType.integer(1, 30))
                        .executes(c -> burst(IntegerArgumentType.getInteger(c, "strength")))))
            ));
    }
}
