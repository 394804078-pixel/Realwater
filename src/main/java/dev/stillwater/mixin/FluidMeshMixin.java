package dev.stillwater.mixin;

import dev.stillwater.WaterVertices;
import net.minecraft.block.BlockState;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.block.BlockRenderManager;
import net.minecraft.fluid.FlowableFluid;
import net.minecraft.fluid.FluidState;
import net.minecraft.fluid.Fluids;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.BlockRenderView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(BlockRenderManager.class)
abstract class FluidMeshMixin {
    // Wrap before Fabric delegates to the registered fluid renderer. This also covers waterlogged blocks.
    @ModifyArg(method = "renderFluid", index = 2, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/render/block/FluidRenderer;render(Lnet/minecraft/world/BlockRenderView;" +
            "Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/client/render/VertexConsumer;" +
            "Lnet/minecraft/block/BlockState;Lnet/minecraft/fluid/FluidState;)V"))
    private VertexConsumer stillwater$tag(BlockRenderView world, BlockPos pos, VertexConsumer buffer,
                                          BlockState block, FluidState fluid) {
        if (fluid.getFluid() == Fluids.WATER) return new WaterVertices(buffer, Vec3d.ZERO);
        if (fluid.getFluid() != Fluids.FLOWING_WATER) return buffer;
        if (!fluid.get(FlowableFluid.FALLING)) return new WaterVertices(buffer, fluid.getVelocity(world, pos));
        int above = 0;
        BlockPos.Mutable cursor = pos.mutableCopy();
        while (above < 62 && stillwater$falling(world.getFluidState(cursor.setY(pos.getY() + above + 1)))) {
            above++;
        }
        boolean bottom = !stillwater$falling(world.getFluidState(cursor.setY(pos.getY() - 1)));
        return new WaterVertices(buffer, (pos.getY() & 15), above, bottom);
    }

    @org.spongepowered.asm.mixin.Unique
    private static boolean stillwater$falling(FluidState state) {
        return state.isOf(Fluids.FLOWING_WATER) && state.get(FlowableFluid.FALLING);
    }
}
