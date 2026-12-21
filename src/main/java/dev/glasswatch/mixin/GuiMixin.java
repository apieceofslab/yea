package dev.glasswatch.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.glasswatch.GlassWatchClient;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.Screen;

/** Lets GlassWatch swallow the orders screen so it is never drawn during a background refresh. */
@Mixin(Gui.class)
public abstract class GuiMixin {

    @Inject(method = "setScreen", at = @At("HEAD"), cancellable = true)
    private void glasswatch$hideOrdersScreen(Screen screen, CallbackInfo ci) {
        GlassWatchClient mod = GlassWatchClient.INSTANCE;
        if (screen != null && mod != null && mod.shouldHide(screen)) {
            ci.cancel();
        }
    }
}
