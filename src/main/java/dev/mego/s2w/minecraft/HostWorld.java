package dev.mego.s2w.minecraft;

import com.mojang.authlib.GameProfile;
import dev.mego.s2w.identity.ProfileBook;
import dev.mego.s2w.mixin.ServerConnectionsAccess;
import dev.mego.s2w.session.Endpoint;
import dev.mego.s2w.session.Permit;
import dev.mego.s2w.transport.S2wChannel;
import java.io.IOException;
import org.slf4j.LoggerFactory;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerHandshakePacketListenerImpl;
import net.minecraft.world.level.storage.LevelResource;

public final class HostWorld implements Endpoint {
    private static final AtomicReference<HostWorld> ACTIVE = new AtomicReference<>();
    private final IntegratedServer server;
    private final Set<UUID> guests = ConcurrentHashMap.newKeySet();
    private final ProfileBook profiles;

    private HostWorld(IntegratedServer server) {
        this.server = server;
        profiles = new ProfileBook(server.getWorldPath(LevelResource.ROOT));
    }

    private static Refused registryFailure(IOException e) {
        LoggerFactory.getLogger("Steam2World").error("Cannot read or save the local profile registry", e);
        return new Refused("registry");
    }

    public static HostWorld start(Minecraft client) {
        var server = client.getSingleplayerServer();
        if (server == null || !server.isRunning() || server.isPublished() || !client.allowsMultiplayer()
                || client.getConnection() == null || server.getSingleplayerProfile() == null)
            throw new Refused("access");
        client.prepareForMultiplayer();
        client.getConnection().prepareKeyPair();
        var world = new HostWorld(server);
        if (!ACTIVE.compareAndSet(null, world)) throw new Refused("busy");
        return world;
    }

    public static HostWorld current() { return ACTIVE.get(); }
    public IntegratedServer server() { return server; }

    public static boolean published(MinecraftServer server) {
        HostWorld host = ACTIVE.get();
        return host != null && host.server == server;
    }

    public static boolean guest(MinecraftServer server, UUID id) {
        HostWorld host = ACTIVE.get();
        return host != null && host.server == server && host.guests.contains(id);
    }

    @Override public boolean active() { return ACTIVE.get() == this && server.isRunning(); }
    @Override public void closed(String reason) { ACTIVE.compareAndSet(this, null); }

    private void validate(Permit permit, GameProfile profile) {
        if (!active() || !permit.valid() || !server.getConnection().running) throw new Refused("closed");
        var players = server.getPlayerList();
        if (players.getPlayerCount() >= players.getMaxPlayers()) throw new Refused("full");
        if (players.getPlayerByName(permit.name()) != null || profile != null && players.getPlayer(profile.id()) != null)
            throw new Refused("name");
    }

    @Override public CompletableFuture<S2wChannel> attach(Permit permit) {
        return CompletableFuture.supplyAsync(() -> {
            validate(permit, null);
            return server.getSingleplayerProfile();
        }, server).thenApplyAsync(owner -> {
            if (!permit.valid() || !active()) throw new Refused("closed");
            try { return profiles.resolve(permit.remote(), permit.name(), owner); }
            catch (IOException error) { throw registryFailure(error); }
        }).thenCompose(profile -> {
            var address = new GameAddress(permit, this, profile);
            return Channels.attach(permit, address, PacketFlow.SERVERBOUND, server, connection -> {
                validate(permit, profile);
                if (!address.allowed(server)) throw new Refused("access");
                connection.setListenerForServerboundHandshake(new ServerHandshakePacketListenerImpl(server, connection));
                guests.add(profile.id());
                ((ServerConnectionsAccess) server.getConnection()).s2w$pending().add(connection);
            });
        });
    }
}
