package dev.mego.s2w.client;

import dev.mego.s2w.S2wClient;
import dev.mego.s2w.minecraft.GuestScreen;
import dev.mego.s2w.minecraft.HostWorld;
import dev.mego.s2w.session.Endpoint;
import dev.mego.s2w.session.SessionView;
import dev.mego.s2w.steam.SteamWorker;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import static dev.mego.s2w.session.SessionView.Phase.*;

public final class SteamScreen extends Screen {
    private static final SteamWorker STEAM = S2wClient.STEAM;
    private final Screen parent;
    private final boolean world;
    private HeaderAndFooterLayout layout;
    private PlayerListWidget players;
    private Button action;
    private SessionView view;
    private SessionView.Invitation displayed;
    private boolean inviteOnly = true;
    private String temporary;
    private int remaining;

    public SteamScreen(Screen parent) {
        super(Component.literal("Steam2World"));
        this.parent = parent;
        world = minecraft.getSingleplayerServer() != null;
        STEAM.start(minecraft.gameDirectory.toPath());
    }

    @Override public void added() { STEAM.browsing(true); }
    @Override public void removed() { STEAM.browsing(false); }

    private static Component tr(String key, Object... args) { return Component.translatable("s2w." + key, args); }

    private static Button button(Component label, int width, Runnable press) {
        return Button.builder(label, b -> press.run()).width(width).build();
    }

    private void flash(String key) {
        temporary = key;
        remaining = 60;
        rebuildWidgets();
    }

    @Override protected void init() {
        boolean focused = players != null && players.isFocused();
        long selected = players == null || players.current() == null ? 0 : players.current().id();
        double scroll = players == null ? 0 : players.scrollAmount();
        action = null;
        view = STEAM.view();
        if (view.hosting()) inviteOnly = view.inviteOnly();
        boolean unavailable = view.phase() == ERROR || view.phase() == OFF;
        layout = new HeaderAndFooterLayout(this, 46, unavailable ? 36 : 60);
        var header = layout.addToHeader(LinearLayout.vertical().spacing(4));
        header.defaultCellSetting().alignHorizontallyCenter();
        header.addChild(new StringWidget(title, font));
        Component status = statusLine().copy().withStyle(ChatFormatting.GRAY);
        header.addChild(new MultiLineTextWidget(status, font).setMaxWidth(300).setCentered(true));

        players = layout.addToContents(new PlayerListWidget(minecraft, width, layout,
                this::selectionChanged, this::activate));
        players.populate(view, world, selected);
        if (players.children().isEmpty()) {
            var message = new MultiLineTextWidget(emptyMessage(), font).setMaxWidth(Math.min(width - 32, 310))
                    .setCentered(true);
            layout.addToContents(message);
        }

        var footer = layout.addToFooter(LinearLayout.vertical().spacing(4));
        footer.defaultCellSetting().alignHorizontallyCenter();
        if (unavailable) {
            var row = footer.addChild(LinearLayout.horizontal().spacing(4));
            row.addChild(button(tr("retry"), 150, () -> STEAM.start(minecraft.gameDirectory.toPath())));
            row.addChild(button(CommonComponents.GUI_BACK, 150, this::onClose));
        } else {
            var primary = footer.addChild(LinearLayout.horizontal().spacing(4));
            var secondary = footer.addChild(LinearLayout.horizontal().spacing(4));
            if (world && !view.hosting()) {
                var mode = CycleButton.booleanBuilder(tr("private"), tr("friends_only"), inviteOnly)
                        .create(0, 0, 150, 20, tr("access_mode"), (b, value) -> inviteOnly = value);
                mode.active = view.phase() == IDLE;
                primary.addChild(mode);
                if (view.phase() == OPENING) {
                    primary.addChild(button(CommonComponents.GUI_CANCEL, 150, this::stopWorld));
                } else primary.addChild(button(tr("open"), 150, this::host)).active = view.phase() == IDLE;
            } else {
                action = primary.addChild(button(tr(world ? "invite" : "join"), 150, this::activate));
                if (world) {
                    var copy = primary.addChild(button(tr("copy"), 150, this::copyCode));
                    copy.setTooltip(Tooltip.create(tr("copy_tip")));
                } else {
                    primary.addChild(button(tr("join_code"), 150, () -> minecraft.gui.setScreen(new LobbyCodeScreen(this))))
                            .active = view.phase() == IDLE;
                }
            }
            int refresh = world && view.hosting() ? 100 : 150;
            secondary.addChild(button(Component.translatable("selectServer.refresh"), refresh, STEAM::refresh))
                    .active = view.phase() == IDLE || view.hosting();
            if (world && view.hosting()) secondary.addChild(button(tr("close"), 100, this::stopWorld));
            secondary.addChild(button(CommonComponents.GUI_BACK, refresh, this::onClose));
        }
        layout.visitWidgets(this::addRenderableWidget);
        layout.arrangeElements();
        players.setScrollAmount(scroll);
        selectionChanged();
        if (focused && players.current() != null) setInitialFocus(players);
    }

    private Component statusLine() {
        if (remaining > 0) return tr("status." + temporary);
        if (view.phase() == ERROR || view.phase() == OFF) return tr("status.off");
        if (view.hosting() && view.notice().equals("hosting"))
            return tr("access_info", tr(view.inviteOnly() ? "private" : "friends_only"), view.guests().size());
        if (view.phase() == IDLE && view.notice().equals("idle")) return tr(world ? "friends" : "worlds");
        return tr("status." + view.notice());
    }

    private Component emptyMessage() {
        if (view.phase() == ERROR || view.phase() == OFF) return tr("status." + view.notice());
        if (view.phase() == STARTING || view.phase() == OPENING) return CommonComponents.EMPTY;
        return tr(world ? "empty_host" : "empty_guest").copy().append("\n")
                .append(tr(world ? "no_friends_tip" : "open_tip").copy().withStyle(ChatFormatting.GRAY));
    }

    private void selectionChanged() {
        if (action == null) return;
        var player = players.current();
        action.active = player != null && (world ? view.hosting() : view.phase() == IDLE);
        action.setMessage(tr(!world ? "join" : player != null && player.guest() ? "kick" : "invite"));
    }

    private void activate() {
        var player = players.current();
        if (player == null || action == null || !action.active) return;
        if (!world) {
            join(player.lobby(), player.id());
        } else if (player.guest()) {
            minecraft.gui.setScreen(new ConfirmScreen(yes -> {
                minecraft.gui.setScreen(this);
                if (yes && !STEAM.kick(player.id())) flash("busy");
            }, tr("confirm_remove", player.name()), tr("reinvite"), tr("kick"), CommonComponents.GUI_CANCEL));
        } else if (!STEAM.invite(player.id())) {
            flash("busy");
        }
    }

    private void copyCode() {
        minecraft.keyboardHandler.setClipboard(Long.toUnsignedString(view.lobby()));
        flash("copied");
    }

    private void host() {
        try {
            var endpoint = HostWorld.start(minecraft);
            if (!STEAM.host(endpoint, inviteOnly)) {
                endpoint.closed("closed");
                flash("steam_offline");
            }
        } catch (Endpoint.Refused denied) {
            flash("lan");
        }
    }

    private void stopWorld() {
        var endpoint = HostWorld.current();
        if (endpoint != null) endpoint.closed("closed");
    }

    void join(long lobby, long owner) {
        if (!world && STEAM.view().phase() == IDLE && minecraft.allowsMultiplayer()) {
            new GuestScreen(this).start(lobby, owner);
        } else minecraft.gui.setScreen(this);
    }

    @Override public void tick() {
        boolean expired = remaining > 0 && --remaining == 0;
        var current = STEAM.view();
        if (!current.equals(view) || expired) rebuildWidgets();
        var invitation = view.invitation();
        if (invitation == null) displayed = null;
        if (!world && view.phase() == IDLE && invitation != null && !invitation.equals(displayed)) {
            displayed = invitation;
            minecraft.gui.setScreen(new ConfirmScreen(yes -> {
                STEAM.dismiss(invitation);
                if (yes) join(invitation.lobby(), invitation.friend());
                else minecraft.gui.setScreen(this);
            }, tr("invitation"), tr("invited_by", invitation.name()), tr("join"), CommonComponents.GUI_CANCEL));
        }
    }

    @Override public void onClose() { minecraft.gui.setScreen(parent); }
}
