package io.github.kunaigear.postcards.mixin;

import io.github.kunaigear.postcards.Postcards;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * A dedicated server stops ticking after it has been empty for a while ("pause-when-empty-seconds").
 * Chunks don't load and the in-game time stands still while it's paused.
 */
@Mixin(DedicatedServer.class)
public abstract class DedicatedServerMixin {
    @Inject(method = "pauseWhenEmptySeconds", at = @At("HEAD"), cancellable = true)
    private void postcards$stayAwake(CallbackInfoReturnable<Integer> cir) {
        Postcards mod = Postcards.get();
        if (mod != null && mod.keepsAwake()) {
            cir.setReturnValue(0);
        }
    }
}
