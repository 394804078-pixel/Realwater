package dev.stillwater.mixin;

import dev.stillwater.liquid.LiquidController;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.network.packet.s2c.play.ExplosionS2CPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPlayNetworkHandler.class)
abstract class ExplosionMixin {
    @Inject(method = "onExplosion", at = @At("TAIL"))
    private void stillwater$blast(ExplosionS2CPacket packet, CallbackInfo ci) {
        LiquidController.explosion(packet.getX(), packet.getY(), packet.getZ(), packet.getRadius());
    }
}
