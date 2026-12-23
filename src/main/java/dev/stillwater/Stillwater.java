package dev.stillwater;

import dev.stillwater.physics.WaterField;
import dev.stillwater.liquid.LiquidController;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientWorldEvents;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.CoreShaderRegistrationCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

public final class Stillwater implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("Stillwater");
    private static final Path SETTINGS = FabricLoader.getInstance().getConfigDir().resolve("stillwater-mode.txt");

    enum Mode {
        NATURAL(1f), WINDY(1.75f), VANILLA(0), CALM(0.42f);
        final float waves;

        Mode(float waves) { this.waves = waves; }
    }

    static Mode mode = Mode.NATURAL;

    public static boolean enabled() { return mode != Mode.VANILLA; }

    @Override
    public void onInitializeClient() {
        if (Files.isRegularFile(SETTINGS)) {
            try {
                mode = Mode.valueOf(Files.readString(SETTINGS).trim().toUpperCase(Locale.ROOT));
            } catch (IOException | IllegalArgumentException e) {
                LOG.warn("Using natural water. Unable to read {}", SETTINGS, e);
            }
        }

        CoreShaderRegistrationCallback.EVENT.register(context -> {
            context.register(Identifier.of("stillwater", "water"), VertexFormats.POSITION_COLOR_TEXTURE_LIGHT_NORMAL,
                    WaterPass::setProgram);
            context.register(Identifier.of("stillwater", "underwater"), VertexFormats.POSITION,
                    WaterPass::setUnderwaterProgram);
        });
        LiquidController.register();
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            LiquidController.clear();
            WaterPass.release();
        });
        ClientWorldEvents.AFTER_CLIENT_WORLD_CHANGE.register((client, world) -> {
            LiquidController.clear();
            WaterField.reset();
        });
        ClientTickEvents.END_WORLD_TICK.register(world -> {
            if (mode != Mode.VANILLA) WaterField.tick(world);
        });

        var cycle = KeyBindingHelper.registerKeyBinding(
                new KeyBinding("key.stillwater.cycle", GLFW.GLFW_KEY_K, "key.categories.misc"));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (cycle.wasPressed()) {
                Mode[] modes = Mode.values();
                mode = modes[(mode.ordinal() + 1) % modes.length];
                if (mode == Mode.VANILLA) WaterPass.release();
                client.inGameHud.setOverlayMessage(Text.translatable("stillwater.mode." +
                        mode.name().toLowerCase(Locale.ROOT)), false);
                try {
                    Files.writeString(SETTINGS, mode.name() + System.lineSeparator());
                } catch (IOException e) {
                    LOG.warn("Could not save water mode", e);
                }
            }
        });
        LOG.info("Stillwater initialized in {} mode", mode);
    }
}
