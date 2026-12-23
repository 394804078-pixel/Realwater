package dev.stillwater.mixin;

import dev.stillwater.liquid.LiquidController;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftClient.class)
abstract class BucketMixin {
    @Shadow private int itemUseCooldown;

    @Inject(method="doItemUse", at=@At("HEAD"), cancellable=true)
    private void stillwater$pour(CallbackInfo ci) {
        if (LiquidController.bucket((MinecraftClient)(Object)this)) {
            itemUseCooldown = 4;
            ci.cancel();
        }
    }
}
