package dev.mego.s2w.transport;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import java.io.IOException;
import java.net.SocketAddress;
import java.util.concurrent.atomic.AtomicBoolean;

/** A byte-stream Netty channel. Only the Steam worker touches native handles. */
public final class S2wChannel extends AbstractChannel {
    private static final ChannelMetadata METADATA = new ChannelMetadata(false);
    private final ChannelConfig options = new DefaultChannelConfig(this);
    private final SocketAddress remote;
    private final ByteQueue in = new ByteQueue();
    private final ByteQueue out = new ByteQueue();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final AtomicBoolean resumeScheduled = new AtomicBoolean();
    private volatile boolean open = true;
    private volatile boolean throttled;
    private volatile boolean reading;
    private volatile boolean requested;

    public S2wChannel(SocketAddress remote) {
        super(null);
        this.remote = remote;
    }

    @Override public ChannelConfig config() { return options; }
    @Override public ChannelMetadata metadata() { return METADATA; }
    @Override public boolean isOpen() { return open; }
    @Override public boolean isActive() { return open; }
    @Override protected SocketAddress localAddress0() { return LocalEndpoint.INSTANCE; }
    @Override protected SocketAddress remoteAddress0() { return remote; }
    @Override protected boolean isCompatible(EventLoop loop) { return true; }
    @Override protected void doBind(SocketAddress address) { throw new UnsupportedOperationException(); }
    @Override protected void doDisconnect() { doClose(); }
    @Override protected void doClose() {
        open = false;
        in.close();
        // Outbound disconnect packets are drained by the Steam worker before dispose().
    }
    @Override protected AbstractUnsafe newUnsafe() {
        return new AbstractUnsafe() {
            @Override public void connect(SocketAddress to, SocketAddress from, ChannelPromise promise) {
                promise.setFailure(new UnsupportedOperationException("Use Steam P2P"));
            }
        };
    }

    @Override protected void doWrite(ChannelOutboundBuffer pending) throws Exception {
        while (pending.current() != null) {
            if (!(pending.current() instanceof ByteBuf buf)) throw new IOException("Expected encoded Minecraft bytes");
            out.write(buf);
            pending.remove();
        }
        if (!throttled && out.size() >= ByteQueue.HIGH) {
            throttled = true;
            pending.setUserDefinedWritability(1, false);
            // The Steam thread may have emptied the queue just before throttled became visible.
            restoreWritability();
        }
    }

    @Override protected void doBeginRead() {
        requested = true;
        scheduleReads();
    }

    /** Called after channelActive, handshake listener and server tick registration are complete. */
    public void startReading() {
        reading = true;
        scheduleReads();
    }

    public void receive(byte[] message) throws IOException {
        in.offer(message);
        scheduleReads();
    }

    private void scheduleReads() {
        if (!open || !reading || !isRegistered() || (!requested && !config().isAutoRead()) || in.size() == 0) return;
        if (scheduled.compareAndSet(false, true)) eventLoop().execute(this::drain);
    }

    private void drain() {
        try {
            int count = 0;
            while (open && (requested || config().isAutoRead()) && count < 32) {
                byte[] data = in.poll();
                if (data == null) break;
                requested = false;
                pipeline().fireChannelRead(Unpooled.wrappedBuffer(data));
                count++;
            }
            if (count > 0) pipeline().fireChannelReadComplete();
        } finally {
            scheduled.set(false);
            if (requested || config().isAutoRead()) scheduleReads();
        }
    }

    public byte[] pollOutbound() {
        byte[] data = out.poll();
        if (throttled && out.size() < ByteQueue.LOW && open && isRegistered()
                && resumeScheduled.compareAndSet(false, true)) {
            eventLoop().execute(() -> {
                resumeScheduled.set(false);
                restoreWritability();
            });
        }
        return data;
    }

    /** Keep both writability transitions on the channel's event loop. */
    private void restoreWritability() {
        if (!open || !throttled || out.size() >= ByteQueue.LOW) return;
        throttled = false;
        ChannelOutboundBuffer buffer = unsafe().outboundBuffer();
        if (buffer != null) buffer.setUserDefinedWritability(1, true);
    }

    public int queuedBytes() { return out.size() + in.size(); }

    public void dispose() {
        out.close();
        in.close();
        if (isRegistered()) close();
        else open = false;
    }

    public static final class LocalEndpoint extends SocketAddress {
        public static final LocalEndpoint INSTANCE = new LocalEndpoint();
        private LocalEndpoint() {}
        @Override public String toString() { return "s2w-local"; }
    }
}
