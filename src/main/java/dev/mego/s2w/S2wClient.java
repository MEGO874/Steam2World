package dev.mego.s2w;

import dev.mego.s2w.client.SteamScreen;
import dev.mego.s2w.minecraft.HostWorld;
import dev.mego.s2w.steam.SteamWorker;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;

public final class S2wClient implements ClientModInitializer {
    public static final SteamWorker STEAM = new SteamWorker();
    private static final Component BUTTON_LABEL = Component.literal("Steam");

    @Override public void onInitializeClient() {
        ScreenEvents.AFTER_INIT.register(S2wClient::addSteamButton);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            var host = HostWorld.current();
            if (host != null && host.server() == server) host.closed("closed");
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> STEAM.close());
    }

    private static void addSteamButton(Minecraft client, Screen screen, int width, int height) {
        boolean pause = screen instanceof PauseScreen menu && menu.showsPauseMenu()
                && client.getSingleplayerServer() != null;
        boolean title = screen instanceof TitleScreen;
        if (!pause && !title && !(screen instanceof JoinMultiplayerScreen)) return;

        var widgets = Screens.getWidgets(screen);
        // JoinMultiplayerScreen retains widgets on resize. Fabric fires AFTER_INIT again.
        for (var existing : widgets) {
            if (existing.getMessage() == BUTTON_LABEL) {
                if (screen instanceof JoinMultiplayerScreen) existing.setX(width - existing.getWidth() - 6);
                setAvailability(client, existing);
                return;
            }
        }
        int size = 56;
        int x = width - size - 6;
        int y = 6;
        if (title || pause) {
            // Follow the two-column rows of the vanilla menu. Leave custom layouts alone.
            String caption = Component.translatable(pause ? "menu.returnToGame" : "menu.multiplayer").getString();
            int gap = pause ? 8 : 4;
            for (var widget : widgets) {
                if (widget instanceof Button && widget.getWidth() == 196 + gap && widget.getHeight() == 20
                        && widget.getMessage().getString().equals(caption)) {
                    size = client.font.width(caption) <= 90 ? 98 : 56;
                    widget.setWidth(196 - size);
                    x = widget.getRight() + gap;
                    y = widget.getY();
                    break;
                }
            }
        }
        var button = Button.builder(BUTTON_LABEL, b -> client.gui.setScreen(new SteamScreen(screen)))
                .bounds(x, y, size, 20).build();
        setAvailability(client, button);
        widgets.add(button);
    }

    private static void setAvailability(Minecraft client, AbstractWidget widget) {
        widget.active = client.allowsMultiplayer();
        widget.setTooltip(Tooltip.create(Component.translatable(
                widget.active ? "s2w.tooltip" : "title.multiplayer.disabled")));
    }
}
