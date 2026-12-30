package dev.mego.s2w.minecraft;

import dev.mego.s2w.S2wClient;
import dev.mego.s2w.session.Endpoint;
import dev.mego.s2w.session.Permit;
import dev.mego.s2w.transport.S2wChannel;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.client.multiplayer.LevelLoadTracker;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.chat.report.ReportEnvironment;
import net.minecraft.client.resources.server.ServerPackManager;
import net.minecraft.network.*;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.util.CommonColors;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;

/** Connection screen used only for admitted P2P connections. Never invokes DNS or a TCP bootstrap. */
public final class GuestScreen extends Screen implements Endpoint {
    private final Screen parent;
    private final String name;
    private volatile boolean active = true;
    private volatile Component progress;
    private Connection connection;

    public GuestScreen(Screen parent) {
        super(Component.literal("Steam2World"));
        this.parent = parent;
        this.name = minecraft.getUser().getName();
    }

    public void start(long lobby, long owner) {
        if (minecraft.level != null || minecraft.getSingleplayerServer() != null || !minecraft.allowsMultiplayer()) {
            closed("access");
            return;
        }
        minecraft.disconnectWithProgressScreen(false);
        minecraft.prepareForMultiplayer();
        minecraft.updateReportEnvironment(ReportEnvironment.thirdParty("s2w.invalid"));
        minecraft.gui.setScreen(this);
        if (!S2wClient.STEAM.join(this, lobby, owner, name)) closed("steam_offline");
    }

    @Override protected void init() {
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose())
                .bounds(width / 2 - 100, height / 4 + 132, 200, 20).build());
    }

    @Override public boolean active() { return active; }

    @Override public CompletableFuture<S2wChannel> attach(Permit permit) {
        var address = new GameAddress(permit, null, null);
        return Channels.attach(permit, address, PacketFlow.CLIENTBOUND, minecraft, c -> {
            if (!active || minecraft.gui.screen() != this || !minecraft.allowsMultiplayer())
                throw new Refused("closed");
            connection = c;
            var data = new ServerData("Steam2World", "s2w.invalid", ServerData.Type.OTHER);
            minecraft.getDownloadedPackSource().configureForServerControl(c, ServerPackManager.PackPromptStatus.PENDING);
            var login = new ClientHandshakePacketListenerImpl(c, minecraft, data, parent, false, null,
                    status -> progress = status, new LevelLoadTracker(), null);
            c.initiateServerboundPlayConnection(new ServerConnectionDetails("s2w.invalid", 0, QueryProperties.EMPTY), login);
            c.send(new ServerboundHelloPacket(name, minecraft.getUser().getProfileId()));
        });
    }

    @Override public void tick() {
        if (connection != null) {
            if (connection.isConnected()) connection.tick();
            else connection.handleDisconnection();
        }
    }

    @Override public void onClose() {
        active = false;
        if (connection != null) connection.disconnect(CommonComponents.GUI_CANCEL);
        minecraft.gui.setScreen(parent);
    }

    @Override public void closed(String reason) {
        boolean wasActive = active;
        active = false;
        minecraft.execute(() -> {
            if (wasActive && minecraft.gui.screen() == this) {
                minecraft.gui.setScreen(new DisconnectedScreen(parent, title, Component.translatable("s2w.status." + reason)));
            }
        });
    }

    @Override public void extractRenderState(GuiGraphicsExtractor g) {
        super.extractRenderState(g);
        Component message = progress != null ? progress : Component.translatable("s2w.status." + S2wClient.STEAM.view().notice());
        g.centeredText(font, message, width / 2, height / 2 - 50, CommonColors.WHITE);
    }
}
