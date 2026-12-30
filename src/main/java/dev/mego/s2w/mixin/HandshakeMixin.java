package dev.mego.s2w.mixin;

import dev.mego.s2w.minecraft.GameAddress;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.handshake.ClientIntent;
import net.minecraft.network.protocol.handshake.ClientIntentionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerHandshakePacketListenerImpl;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerHandshakePacketListenerImpl.class)
abstract class HandshakeMixin {
    @Shadow @Final private MinecraftServer server;
    @Shadow @Final private Connection connection;

    @Inject(method = "handleIntention", at = @At("HEAD"), cancellable = true)
    private void s2w$onlyLogin(ClientIntentionPacket packet, CallbackInfo ci) {
        if (connection.getRemoteAddress() instanceof GameAddress remote &&
                (!remote.allowed(server) || packet.intention() != ClientIntent.LOGIN)) {
            ci.cancel();
            connection.disconnect(Component.translatable("s2w.status.access"));
        }
    }
}
