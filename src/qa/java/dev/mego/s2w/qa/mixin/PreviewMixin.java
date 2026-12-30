package dev.mego.s2w.qa.mixin;

import dev.mego.s2w.qa.QaClient;
import dev.mego.s2w.session.SessionView;
import dev.mego.s2w.steam.Steam;
import dev.mego.s2w.steam.SteamWorker;
import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The screenshots use invented names. Steam authentication and the lobby are unchanged. */
@Mixin(SteamWorker.class)
abstract class PreviewMixin {
    @Inject(method = "view", at = @At("RETURN"), cancellable = true)
    private void s2w$preview(CallbackInfoReturnable<SessionView> ci) {
        if (!"ui".equals(QaClient.ROLE) && !"menu".equals(QaClient.ROLE)) return;
        SessionView v = ci.getReturnValue();
        if (v.phase() != SessionView.Phase.IDLE && !v.hosting()) return;
        var friends = QaClient.preview ? List.of(
                new Steam.Friend(11, "Spruce", 51),
                new Steam.Friend(12, "Birch", 52),
                new Steam.Friend(13, "Alex", 53)) : List.<Steam.Friend>of();
        var guests = QaClient.guestPreview ? List.of(new SessionView.Guest(12, "Birch")) : v.guests();
        var invite = QaClient.invitePreview ? new SessionView.Invitation(51, 11, "Spruce") : null;
        ci.setReturnValue(new SessionView(v.phase(), v.notice(), v.lobby(), v.relay(), v.auth(), v.appId(),
                v.inviteOnly(), friends, guests, invite));
    }
}
