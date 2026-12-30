package dev.mego.s2w.minecraft;

import dev.mego.s2w.session.Endpoint;
import dev.mego.s2w.session.Permit;
import dev.mego.s2w.transport.S2wChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class Channels {
    private static final Executor REGISTER = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("S2W register-", 0).factory());

    private Channels() {}

    static CompletableFuture<S2wChannel> attach(Permit permit, GameAddress address, PacketFlow direction,
                                                 Executor gameThread, Consumer<Connection> ready) {
        var channel = new S2wChannel(address);
        var registration = CompletableFuture.supplyAsync(() -> {
            if (!permit.valid()) throw new Endpoint.Refused("closed");
            Connection connection = Connection.fromChannel(channel, direction, null);
            // Netty can complete the registration promise before channelActive has run.
            channel.eventLoop().submit(() -> {}).syncUninterruptibly();
            if (!connection.isConnected() || connection.isMemoryConnection())
                throw new IllegalStateException("S2W registration failed");
            return connection;
        }, REGISTER).thenApplyAsync(connection -> {
            if (!permit.valid()) throw new Endpoint.Refused("closed");
            ready.accept(connection);
            return channel;
        }, gameThread);
        permit.cancelOnRevoke(registration);
        return registration.whenComplete((value, failure) -> {
            if (failure != null) channel.dispose();
        });
    }
}
