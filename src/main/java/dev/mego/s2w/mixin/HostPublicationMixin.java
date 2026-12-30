package dev.mego.s2w.mixin;

import dev.mego.s2w.minecraft.HostWorld;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.players.NameAndId;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(IntegratedServer.class)
abstract class HostPublicationMixin {
    @Inject(method = "isPublished", at = @At("HEAD"), cancellable = true)
    private void s2w$running(CallbackInfoReturnable<Boolean> ci) {
        if (HostWorld.published((IntegratedServer) (Object) this)) ci.setReturnValue(true);
    }

    // Vanilla unpublishServer stops TCP and kicks every guest. S2W owns a different lifecycle.
    @Inject(method = "unpublishServer", at = @At("HEAD"), cancellable = true)
    private void s2w$protectWorld(CallbackInfoReturnable<Boolean> ci) {
        if (HostWorld.published((IntegratedServer) (Object) this)) ci.setReturnValue(false);
    }

    @Inject(method = "getProfilePermissions", at = @At("HEAD"), cancellable = true)
    private void s2w$guestPermissions(NameAndId user, CallbackInfoReturnable<LevelBasedPermissionSet> ci) {
        var server = (IntegratedServer) (Object) this;
        if (HostWorld.guest(server, user.id()) && !server.isSingleplayerOwner(user)) {
            ci.setReturnValue(LevelBasedPermissionSet.forLevel(PermissionLevel.ALL)); // Level 0
        }
    }
}
