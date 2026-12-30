package dev.mego.s2w.mixin;

import java.util.Queue;
import net.minecraft.network.Connection;
import net.minecraft.server.network.ServerConnectionListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ServerConnectionListener.class)
public interface ServerConnectionsAccess {
    @Accessor("pendingConnections")
    Queue<Connection> s2w$pending();
}
