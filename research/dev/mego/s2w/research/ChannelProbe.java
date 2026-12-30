package dev.mego.s2w.research;

import com.mojang.authlib.GameProfile;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.SocketAddress;
import java.util.*;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.*;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.*;
import net.minecraft.network.protocol.configuration.*;
import net.minecraft.network.protocol.game.*;
import net.minecraft.network.protocol.handshake.*;
import net.minecraft.network.protocol.login.*;
import net.minecraft.network.protocol.login.custom.CustomQueryPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.network.EventLoopGroupHolder;

/** Standalone wire-codec test. Synthetic listeners, no world, accounts, Steam SDK or network sockets. */
public final class ChannelProbe {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    // This bounded experiment moves one batch synchronously. A live transport needs flow control.
    private static final class Wire extends AbstractChannel {
        private final ChannelConfig settings = new DefaultChannelConfig(this);
        private final ByteArrayOutputStream batch = new ByteArrayOutputStream();
        private final Queue<Packet<?>> received = new ArrayDeque<>();
        private final SocketAddress endpoint = new SocketAddress() {
            public String toString() { return "s2w-probe"; }
        };
        private volatile boolean open = true;
        final Connection mc;

        Wire(PacketFlow flow) {
            super(null);
            mc = Connection.fromChannel(this, flow, null);
            runOnLoop(() -> check(mc.isConnected() && !mc.isMemoryConnection(), "unexpected channel type"));
        }

        public ChannelConfig config() { return settings; }
        public ChannelMetadata metadata() { return new ChannelMetadata(false); }
        public boolean isOpen() { return open; }
        public boolean isActive() { return open; }
        protected SocketAddress localAddress0() { return endpoint; }
        protected SocketAddress remoteAddress0() { return endpoint; }
        protected boolean isCompatible(EventLoop loop) { return true; }
        protected void doBind(SocketAddress addr) { throw new UnsupportedOperationException(); }
        protected void doDisconnect() { doClose(); }
        protected void doClose() { open = false; }
        protected void doBeginRead() {}
        protected AbstractUnsafe newUnsafe() {
            return new AbstractUnsafe() {
                public void connect(SocketAddress to, SocketAddress from, ChannelPromise promise) {
                    promise.setFailure(new UnsupportedOperationException());
                }
            };
        }
        protected void doWrite(ChannelOutboundBuffer queue) throws Exception {
            while (queue.current() != null) {
                var buf = (ByteBuf) queue.current();
                buf.readBytes(batch, buf.readableBytes());
                queue.remove();
            }
        }

        void runOnLoop(Runnable action) { eventLoop().submit(action).syncUninterruptibly(); }

        // Use the real flow/protocol defaults. Only consume decoded packets and switch the handshake codec.
        <T extends PacketListener> T sink(Class<T> type) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, m, a) -> {
                if (m.isDefault()) return InvocationHandler.invokeDefault(p, m, a);
                if (m.getName().equals("isAcceptingMessages")) return true;
                if (a != null && a.length == 1 && a[0] instanceof Packet<?> packet) {
                    received.add(packet);
                    if (packet instanceof ClientIntentionPacket) {
                        mc.setupOutboundProtocol(LoginProtocols.CLIENTBOUND);
                        mc.setupInboundProtocol(LoginProtocols.SERVERBOUND, sink(ServerLoginPacketListener.class));
                    }
                    return null;
                }
                throw new AssertionError("Unexpected callback " + m);
            }));
        }

        <T> T expect(Class<T> type) {
            var packet = received.remove();
            check(type.isInstance(packet), "expected " + type + ", got " + packet);
            return type.cast(packet);
        }

        int deliver(Wire to, int maxSlice) {
            return deliver(to, maxSlice, false);
        }

        int deliver(Wire to, int maxSlice, boolean splitLength) {
            byte[] bytes = eventLoop().submit(() -> {
                byte[] data = batch.toByteArray();
                batch.reset();
                return data;
            }).syncUninterruptibly().getNow();
            check(bytes.length > 0, "no outbound bytes");
            to.runOnLoop(() -> {
                for (int pos = 0; pos < bytes.length;) {
                    check(to.isOpen() && to.config().isAutoRead(), "receiver closed or paused");
                    int size = splitLength && pos < 3 ? 1 : Math.min(maxSlice, bytes.length - pos);
                    to.pipeline().fireChannelRead(Unpooled.wrappedBuffer(bytes, pos, size));
                    to.pipeline().fireChannelReadComplete();
                    pos += size;
                }
                check(to.isOpen(), "decoder rejected input");
            });
            return bytes.length;
        }
    }

    private static void experiment(int slice, boolean compression) {
        var guest = new Wire(PacketFlow.CLIENTBOUND);
        var host = new Wire(PacketFlow.SERVERBOUND);
        try {
            var profile = new GameProfile(new UUID(1, 2), "CodecProbe");
            host.runOnLoop(() -> host.mc.setListenerForServerboundHandshake(host.sink(ServerHandshakePacketListener.class)));
            guest.runOnLoop(() -> {
                var target = new ServerConnectionDetails("probe.invalid", 0, QueryProperties.EMPTY);
                guest.mc.initiateServerboundPlayConnection(target, guest.sink(ClientLoginPacketListener.class));
                guest.mc.send(new ServerboundHelloPacket(profile.name(), profile.id()));
            });
            guest.deliver(host, slice);
            var intent = host.expect(ClientIntentionPacket.class);
            check(intent.intention() == ClientIntent.LOGIN && intent.protocolVersion() == 778, "wrong intent");
            var hello = host.expect(ServerboundHelloPacket.class);
            check(hello.name().equals(profile.name()) && hello.profileId().equals(profile.id()), "wrong hello");

            // Stress an existing codec with a payload larger than a single Steam message.
            byte[] blob = new byte[768 * 1024];
            new Random(264).nextBytes(blob);
            var query = new CustomQueryPayload() {
                public Identifier id() { return Identifier.parse("s2w:probe"); }
                public void write(FriendlyByteBuf out) { out.writeBytes(blob); }
            };
            boolean[] verified = {false};
            guest.runOnLoop(() -> {
                if (compression) guest.mc.setupCompression(256, false);
                // Vanilla discards unknown query bodies. Compare all bytes immediately before decoding.
                guest.pipeline().addBefore("decoder", "verify_body", new ChannelInboundHandlerAdapter() {
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        var frame = (ByteBuf) msg;
                        byte[] actual = new byte[blob.length];
                        frame.getBytes(frame.writerIndex() - blob.length, actual);
                        verified[0] = Arrays.equals(actual, blob);
                        ctx.fireChannelRead(msg);
                    }
                });
            });
            host.runOnLoop(() -> {
                if (compression) host.mc.setupCompression(256, true);
                host.mc.send(new ClientboundCustomQueryPacket(42, query));
            });
            int size = host.deliver(guest, 16 * 1024, slice == 1);
            var decoded = guest.expect(ClientboundCustomQueryPacket.class);
            check(size > 512 * 1024 && verified[0] && decoded.transactionId() == 42
                    && decoded.payload().id().equals(query.id()), "payload");
            guest.runOnLoop(() -> guest.pipeline().remove("verify_body"));

            // Synthetic stage changes test serializers only. No authentication or login service is involved.
            host.mc.send(new ClientboundLoginFinishedPacket(profile, new UUID(3, 4), (byte) 0));
            host.deliver(guest, slice);
            check(guest.expect(ClientboundLoginFinishedPacket.class).gameProfile().equals(profile), "profile");
            guest.runOnLoop(() -> {
                guest.mc.setupInboundProtocol(ConfigurationProtocols.CLIENTBOUND, guest.sink(ClientConfigurationPacketListener.class));
                guest.mc.send(ServerboundLoginAcknowledgedPacket.INSTANCE);
                guest.mc.setupOutboundProtocol(ConfigurationProtocols.SERVERBOUND);
            });
            guest.deliver(host, slice);
            host.expect(ServerboundLoginAcknowledgedPacket.class);
            host.runOnLoop(() -> {
                host.mc.setupOutboundProtocol(ConfigurationProtocols.CLIENTBOUND);
                host.mc.setupInboundProtocol(ConfigurationProtocols.SERVERBOUND, host.sink(ServerConfigurationPacketListener.class));
                host.mc.send(ClientboundFinishConfigurationPacket.INSTANCE);
            });
            host.deliver(guest, slice);
            guest.expect(ClientboundFinishConfigurationPacket.class);
            var buffers = RegistryFriendlyByteBuf.decorator(RegistryAccess.EMPTY);
            var inbound = GameProtocols.SERVERBOUND_TEMPLATE.bind(buffers, new GameProtocols.Context() {
                public boolean hasInfiniteMaterials() { return false; }
                public boolean canUseCommandBlocks() { return false; }
            });
            var outbound = GameProtocols.CLIENTBOUND_TEMPLATE.bind(buffers);
            guest.runOnLoop(() -> {
                guest.mc.setupInboundProtocol(outbound, guest.sink(ClientGamePacketListener.class));
                guest.mc.send(ServerboundFinishConfigurationPacket.INSTANCE);
                guest.mc.setupOutboundProtocol(inbound);
            });
            guest.deliver(host, slice);
            host.expect(ServerboundFinishConfigurationPacket.class);
            host.runOnLoop(() -> {
                host.mc.setupOutboundProtocol(outbound);
                host.mc.setupInboundProtocol(inbound, host.sink(ServerGamePacketListener.class));
                host.mc.send(new ClientboundKeepAlivePacket(1234567L));
            });
            host.deliver(guest, slice);
            long nonce = guest.expect(ClientboundKeepAlivePacket.class).getId();
            guest.mc.send(new ServerboundKeepAlivePacket(nonce));
            guest.deliver(host, slice);
            check(host.expect(ServerboundKeepAlivePacket.class).getId() == 1234567L, "keepalive");
            check(host.received.isEmpty() && guest.received.isEmpty(), "unexpected extra packet");
            Bootstrap.realStdoutPrintln("PASS slice=%d compression=%b queryBytes=%d wireBytes=%d PLAY keepalive OK"
                    .formatted(slice, compression, blob.length, size));
        } finally {
            host.close().syncUninterruptibly();
            guest.close().syncUninterruptibly();
        }
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            for (boolean compressed : new boolean[]{false, true})
                for (int slice : new int[]{1, 7, 16384}) experiment(slice, compressed);
        } finally {
            // Only the standalone JVM owns this group. A Fabric mod must never shut it down.
            EventLoopGroupHolder.local().eventLoopGroup().shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
