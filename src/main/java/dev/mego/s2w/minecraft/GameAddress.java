package dev.mego.s2w.minecraft;

import com.mojang.authlib.GameProfile;
import dev.mego.s2w.session.Permit;
import java.net.SocketAddress;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;

/** Created only after Steam authentication and lobby admission. No network-supplied address is trusted. */
public final class GameAddress extends SocketAddress {
    private final String label = "s2w-" + UUID.randomUUID().toString().substring(0, 8);
    private final transient Permit permit;
    private final transient HostWorld host;
    private final transient GameProfile profile;

    GameAddress(Permit permit, HostWorld host, GameProfile profile) {
        this.permit = permit;
        this.host = host;
        this.profile = profile;
    }

    public boolean allowed(MinecraftServer server) {
        return host != null && host.server() == server && host.active() && permit.valid()
                && server.getSingleplayerProfile() != null
                && !profile.id().equals(server.getSingleplayerProfile().id())
                && !profile.name().equalsIgnoreCase(server.getSingleplayerProfile().name());
    }

    public boolean matches(String name) {
        return permit.name().equals(name) && profile.name().equalsIgnoreCase(name);
    }
    public String guestEndReason() { return host == null ? permit.endReason() : null; }

    public GameProfile profile() { return profile; }
    @Override public String toString() { return label; }
}
