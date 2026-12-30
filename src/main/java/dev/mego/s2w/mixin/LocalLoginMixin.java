package dev.mego.s2w.mixin;

import com.mojang.authlib.GameProfile;
import dev.mego.s2w.minecraft.GameAddress;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.util.StringUtil;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The integrated host accepts its own world-local identity only on a pre-admitted Steam channel. */
@Mixin(ServerLoginPacketListenerImpl.class)
abstract class LocalLoginMixin {
    @Shadow @Final private MinecraftServer server;
    @Shadow @Final private Connection connection;
    @Shadow private String requestedUsername;
    @Shadow public abstract void disconnect(Component message);
    @Invoker("startOfflineClientVerification") protected abstract void s2w$verifyLocal(GameProfile profile);
    @Unique private boolean s2w$hello;

    @Inject(method = "handleHello", at = @At("HEAD"), cancellable = true)
    private void s2w$admit(ServerboundHelloPacket hello, CallbackInfo ci) {
        if (!(connection.getRemoteAddress() instanceof GameAddress remote)) return;
        ci.cancel();
        if (s2w$hello || !remote.allowed(server) || !StringUtil.isValidPlayerName(hello.name())
                || !remote.matches(hello.name())) {
            disconnect(Component.translatable("s2w.status.access"));
            return;
        }
        s2w$hello = true;
        requestedUsername = remote.profile().name();
        // Continue at vanilla VERIFYING, preserving Fabric login queries, world limits and bans.
        s2w$verifyLocal(remote.profile());
    }

    @Inject(method = "verifyLoginAndFinishConnectionSetup", at = @At("HEAD"), cancellable = true)
    private void s2w$protectExistingPlayer(GameProfile profile, CallbackInfo ci) {
        if (!(connection.getRemoteAddress() instanceof GameAddress remote)) return;
        var players = server.getPlayerList();
        if (!remote.allowed(server) || !remote.profile().equals(profile) ||
                players.getPlayer(profile.id()) != null || players.getPlayerByName(profile.name()) != null) {
            ci.cancel();
            disconnect(Component.translatable("s2w.status.access"));
        }
    }
}
