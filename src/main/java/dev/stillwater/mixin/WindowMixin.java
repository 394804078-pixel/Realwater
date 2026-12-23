package dev.stillwater.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.util.Window;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Try a compute-capable context, then let vanilla report errors only for its
 * own GL 3.2 request. The first attempt is optional on older hardware. */
@Mixin(Window.class)
abstract class WindowMixin {
    @WrapOperation(method = "<init>", at = @At(value="INVOKE", target=
            "Lorg/lwjgl/glfw/GLFW;glfwCreateWindow(IILjava/lang/CharSequence;JJ)J", remap=false))
    private long stillwater$context(int w, int h, CharSequence title, long monitor, long share, Operation<Long> create) {
        if (Boolean.getBoolean("stillwater.cpu") || System.getProperty("os.name","").startsWith("Mac"))
            return create.call(w,h,title,monitor,share);
        GLFWErrorCallback callback = GLFW.glfwSetErrorCallback(null);
        long window;
        try {
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,3);
            window = create.call(w,h,title,monitor,share);
            GLFW.glfwGetError(null);
        } finally {
            GLFW.glfwSetErrorCallback(callback);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,3);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,2);
        }
        return window != 0 ? window : create.call(w,h,title,monitor,share);
    }
}
