package dev.mego.s2w.mixin;

import com.mojang.authlib.GameProfile;
import dev.mego.s2w.minecraft.GameAddress;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.configuration.ServerboundFinishConfigurationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.*;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerConfigurationPacketListenerImpl.class)
abstract class ConfigurationMixin extends ServerCommonPacketListenerImpl {
    @Shadow @Final private GameProfile gameProfile;

    protected ConfigurationMixin(MinecraftServer server, Connection connection, CommonListenerCookie cookie) {
        super(server, connection, cookie);
    }

    @Inject(method = "handleConfigurationFinished", at = @At("HEAD"), cancellable = true)
    private void s2w$recheck(ServerboundFinishConfigurationPacket packet, CallbackInfo ci) {
        if (connection.getRemoteAddress() instanceof GameAddress remote &&
                (!remote.allowed(server) || !remote.profile().equals(gameProfile))) {
            ci.cancel();
            disconnect(Component.translatable("s2w.status.access"));
        }
    }
}
