package dev.mego.s2w;

import com.mojang.authlib.GameProfile;
import dev.mego.s2w.identity.ProfileBook;
import dev.mego.s2w.session.Endpoint;
import dev.mego.s2w.session.Protocol;
import dev.mego.s2w.steam.LibraryChecks;
import dev.mego.s2w.transport.ByteQueue;
import dev.mego.s2w.transport.S2wChannel;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.local.LocalIoHandler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

public final class SelfTest {
    interface Attempt { void run() throws Exception; }

    static void check(boolean test, String message) {
        if (!test) throw new AssertionError(message);
    }

    static void fails(Class<? extends Throwable> type, String message, Attempt attempt) throws Exception {
        try { attempt.run(); }
        catch (Exception e) {
            if (!type.isInstance(e) || message != null && !message.equals(e.getMessage())) throw new AssertionError("Wrong failure", e);
            return;
        }
        throw new AssertionError("Expected " + type + " " + message);
    }

    private static void protocol() throws Exception {
        var room = new Protocol.Room(20, 42, UUID.randomUUID());
        var other = new Protocol.Room(20, 42, UUID.randomUUID());
        String name = "_0123456789Abcde";
        byte[] hello = Protocol.hello(room, name);
        check(Protocol.readHello(room, hello).equals(name), "Hello changed");
        check(Protocol.readReply(room, Protocol.ready(room)).accepted(), "No READY");
        var reply = Protocol.readReply(room, Protocol.reject(room, "profile"));
        check(!reply.accepted() && reply.reason().equals("profile"), "Rejection lost");
        for (String bad : List.of("", "a b", name + "1", "Имя", "test\n", "abc-12", "/op")) {
            check(!Protocol.validName(bad), "Unexpected local name");
            fails(IllegalArgumentException.class, null, () -> Protocol.hello(room, bad));
        }
        for (byte[] bad : List.of(Arrays.copyOf(hello, hello.length - 1), Arrays.copyOf(hello, hello.length + 1),
                Protocol.ready(room), Protocol.hello(other, name), new byte[1025], new byte[0])) {
            fails(IOException.class, null, () -> Protocol.readHello(room, bad));
        }
        for (int i = 0; i < 43; i++) {
            byte[] changed = hello.clone();
            changed[i] ^= 1;
            fails(IOException.class, null, () -> Protocol.readHello(room, changed));
        }
        fails(IOException.class, null, () -> Protocol.readReply(room, hello));
        System.out.println("PASS control protocol, version, epoch, frame lengths, profile syntax");
    }

    private static void profiles(Path world) throws Exception {
        var book = new ProfileBook(world);
        var owner = new GameProfile(UUID.randomUUID(), "Host");
        fails(Endpoint.Refused.class, "name", () -> book.resolve(123, "HOST", owner));
        fails(Endpoint.Refused.class, "access", () -> book.resolve(0, "Guest", owner));
        var guest = book.resolve(123, "Guest", owner);
        check(!guest.id().equals(owner.id()), "Owner identity assigned");
        var reopened = new ProfileBook(world);
        check(guest.equals(reopened.resolve(123, "guest", owner)), "Saved identity lost");
        fails(Endpoint.Refused.class, "profile", () -> reopened.resolve(123, "Other", owner));
        fails(Endpoint.Refused.class, "name", () -> reopened.resolve(124, "GuEsT", owner));
        fails(Endpoint.Refused.class, "access", () -> reopened.resolve(123, "Guest", new GameProfile(guest.id(), "Owner")));
        var other = reopened.resolve(124, "Other", owner);
        check(!guest.id().equals(other.id()), "Duplicate guest identity");
        var third = book.resolve(125, "Third", owner);
        check(other.equals(book.resolve(124, "Other", owner)) && third.equals(reopened.resolve(125, "Third", owner)),
                "One session overwrote the other");
        var data = world.resolve("s2w-players.properties");
        for (var invalid : List.of("wrong=bad", "", "1=0-0-0-0-1,Bob", "01=" + guest.id() + ",Bob",
                "1=" + guest.id() + ",Bob\n1=" + UUID.randomUUID() + ",Sam", "1=" + guest.id() + ",Bob\n2=" + guest.id() + ",Sam",
                "1=" + guest.id() + ",Bob\n2=" + UUID.randomUUID() + ",bob")) {
            Files.writeString(data, invalid);
            fails(IOException.class, null, () -> book.resolve(123, "Guest", owner));
            check(Files.readString(data).equals(invalid), "Corrupt save overwritten");
        }
        Files.delete(data);
        System.out.println("PASS saved UUID, cross-session writes, name reservations, corrupt registry refusal");
    }

    private static void queues() throws Exception {
        var q = new ByteQueue();
        var random = new Random(264);
        byte[] original = new byte[768 * 1024 + 83];
        random.nextBytes(original);
        for (int i = 0; i < original.length; ) {
            int take = Math.min(original.length - i, random.nextInt(1, ByteQueue.SLICE * 3));
            ByteBuf chunk = Unpooled.wrappedBuffer(original, i, take);
            try { q.write(chunk); } finally { chunk.release(); }
            i += take;
        }
        check(q.size() == original.length, "Queue size");
        var reconstructed = new ByteArrayOutputStream();
        while (q.size() != 0) {
            byte[] data = q.poll();
            check(data.length > 0 && data.length <= ByteQueue.SLICE, "Invalid slice");
            reconstructed.write(data);
        }
        check(Arrays.equals(original, reconstructed.toByteArray()), "Stream differs");
        q.offer(new byte[]{1});
        q.offer(new byte[]{2});
        check(Arrays.equals(q.poll(), new byte[]{1, 2}), "Small writes not coalesced");
        fails(IOException.class, null, () -> q.offer(new byte[0]));
        fails(IOException.class, null, () -> q.offer(new byte[ByteQueue.SLICE + 1]));
        var full = new ArrayList<ByteQueue>();
        var part = new byte[ByteQueue.SLICE];
        for (int i = 0; i < 4; i++) {
            var other = new ByteQueue();
            for (int j = 0; j < ByteQueue.LIMIT; j += part.length) other.offer(part);
            fails(IOException.class, null, () -> other.offer(part));
            full.add(other);
        }
        fails(IOException.class, "S2W global queue full", () -> q.offer(part));
        full.forEach(ByteQueue::close);
        q.offer(part);
        q.close();
        q.close();
        check(q.size() == 0, "Budget not released");
        fails(IOException.class, null, () -> q.offer(part));
        System.out.println("PASS segmentation, coalescing, integrity, peer and process memory limits");
    }

    static void sync(Channel c) {
        c.eventLoop().submit(() -> {}).syncUninterruptibly();
    }

    private static void channel(EventLoopGroup group) throws Exception {
        var channel = new S2wChannel(S2wChannel.LocalEndpoint.INSTANCE);
        channel.config().setAutoRead(false);
        var captured = new ByteArrayOutputStream();
        channel.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
            @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) throws IOException {
                data.readBytes(captured, data.readableBytes());
            }
        });
        group.register(channel).sync();
        try {
            channel.receive(new byte[]{1, 2});
            channel.read();
            sync(channel);
            check(captured.size() == 0, "Read before admission");
            channel.startReading();
            sync(channel);
            check(captured.size() == 2, "Manual read lost");
            channel.receive(new byte[]{3});
            sync(channel);
            check(captured.size() == 2, "autoRead=false ignored");
            channel.config().setAutoRead(true);
            sync(channel);
            sync(channel);
            check(Arrays.equals(new byte[]{1, 2, 3}, captured.toByteArray()), "Resume lost bytes");
            channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[ByteQueue.HIGH])).sync();
            sync(channel);
            check(!channel.isWritable(), "High watermark not applied");
            while (channel.pollOutbound() != null) { }
            sync(channel);
            check(channel.isWritable(), "Low watermark not applied");
            // Race the Netty writer against the consumer without an extra empty poll to unstick it.
            byte[] bulk = new byte[ByteQueue.HIGH + 179];
            for (int pass = 0; pass < 20; pass++) {
                var written = channel.writeAndFlush(Unpooled.wrappedBuffer(bulk));
                long start = System.nanoTime();
                int bytes = 0;
                while (bytes < bulk.length) {
                    byte[] data = channel.pollOutbound();
                    if (data != null) bytes += data.length;
                    else Thread.onSpinWait();
                    check(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "Stalled writer");
                }
                written.sync();
                sync(channel);
                check(bytes == bulk.length && channel.queuedBytes() == 0 && channel.isWritable(),
                        "Unwritable channel after concurrent drain");
            }
            channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[]{77})).sync();
            channel.close().sync();
            check(Arrays.equals(channel.pollOutbound(), new byte[]{77}), "Last disconnect bytes lost");
        } finally {
            channel.dispose();
        }
        System.out.println("PASS Netty admission, manual reads, concurrent 40 MiB drain, watermarks and disconnect");
    }

    public static void main(String[] args) throws Exception {
        protocol();
        Path dir = Files.createTempDirectory(Path.of("."), "s2w-");
        try {
            profiles(dir);
            LibraryChecks.run(dir);
            dev.mego.s2w.steam.WorkerChecks.run(dir);
        } finally {
            Files.deleteIfExists(dir);
        }
        queues();
        var group = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
        try {
            channel(group);
            SessionChecks.run(group);
        } finally {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
        }
    }
}
