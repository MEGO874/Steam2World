package dev.mego.s2w.mixin;

import dev.mego.s2w.minecraft.GameAddress;
import java.net.SocketAddress;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Supply the transport failure only if Minecraft did not receive a more specific disconnect packet. */
@Mixin(Connection.class)
abstract class DisconnectMixin {
    @Shadow public abstract SocketAddress getRemoteAddress();

    @Inject(method = "getDisconnectionDetails", at = @At("RETURN"), cancellable = true)
    private void s2w$transportFailure(CallbackInfoReturnable<DisconnectionDetails> ci) {
        if (ci.getReturnValue() != null || !(getRemoteAddress() instanceof GameAddress address)) return;
        String reason = address.guestEndReason();
        if (reason != null && !reason.equals("closed")) {
            ci.setReturnValue(new DisconnectionDetails(Component.translatable("s2w.status." + reason)));
        }
    }
}
