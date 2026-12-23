package dev.stillwater.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.stillwater.WaterPass;
import net.minecraft.client.gl.ShaderProgram;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.WorldRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(WorldRenderer.class)
abstract class WorldRendererMixin {
    // Only replace the local draw program. Keep the global RenderSystem state untouched.
    @ModifyExpressionValue(method = "renderLayer", at = @At(value = "INVOKE", target =
            "Lcom/mojang/blaze3d/systems/RenderSystem;getShader()Lnet/minecraft/client/gl/ShaderProgram;"))
    private ShaderProgram stillwater$select(ShaderProgram original, RenderLayer layer, double x, double y, double z,
                                           Matrix4f modelView, Matrix4f projection) {
        if (layer != RenderLayer.getTranslucent()) return original;
        return WaterPass.prepare(original, x, y, z, modelView, projection);
    }
}
