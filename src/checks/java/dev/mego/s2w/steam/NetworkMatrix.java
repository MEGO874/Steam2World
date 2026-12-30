package dev.mego.s2w.steam;

import com.sun.jna.*;
import dev.mego.s2w.session.Protocol;
import dev.mego.s2w.transport.S2wChannel;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.local.LocalIoHandler;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static dev.mego.s2w.steam.Steam.*;

/** Exercises reliable Steamworks UDP through loopback-only network paths. Never substitutes a
 * local connection's flags for authenticated SDR in the player mod. No external targets or peers. */
public final class NetworkMatrix {
    private interface LabApi extends Library {
        int SteamAPI_ISteamNetworkingSockets_CreateListenSocketIP(Pointer sockets, Pointer address, int count, Pointer options);
        int SteamAPI_ISteamNetworkingSockets_ConnectByIPAddress(Pointer sockets, Pointer address, int count, Pointer options);
        void SteamAPI_SteamNetworkingIPAddr_SetIPv4(Pointer addr, int ip, short port);
    }

    private static final String TOOL = System.getProperty("s2w.netlab");
    private static final int PAYLOAD = 128 * 1024 + 29;
    private static final InetAddress LOOPBACK = InetAddress.ofLiteral("127.0.0.1");
    private static final String HEADER = "scenario,hostVpn,clientVpn,hostFilter,clientFilter,result,ms,bytesEachWay,passed,dropped,duplicates,delayed,viaHostTunnel,viaClientTunnel,filteredHostProbes,filteredClientProbes,blockedHost,blockedClient,remaps";
    private static final Set<String> BLOCKED = Set.of("no-host-egress", "no-client-egress", "closed", "cut");

    private final NativeSteam steam;
    private final LabApi lab;
    private final Pointer sockets;
    private final EventLoopGroup loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());

    NetworkMatrix(NativeSteam steam, SteamApi api, Path library) {
        this.steam = steam;
        lab = Native.load(library.toString(), LabApi.class);
        sockets = api.SteamAPI_SteamNetworkingSockets_SteamAPI_v013();
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static void intOption(Memory options, int idx, int key, int value) {
        options.setInt(16L * idx, key);
        options.setInt(16L * idx + 4, 1);
        options.setInt(16L * idx + 8, value);
    }

    private static final class Pipe implements AutoCloseable {
        final S2wChannel channel = new S2wChannel(S2wChannel.LocalEndpoint.INSTANCE);
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final byte[] expected = new byte[PAYLOAD];
        byte[] pending;
        Pipe(EventLoopGroup loop, int seed) {
            new Random(seed).nextBytes(expected);
            channel.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) throws IOException {
                    data.readBytes(received, data.readableBytes());
                }
            });
            loop.register(channel).syncUninterruptibly();
            channel.startReading();
            channel.writeAndFlush(Unpooled.wrappedBuffer(expected)).syncUninterruptibly();
        }
        void advance(NativeSteam steam, int handle) {
            if (pending == null) pending = channel.pollOutbound();
            if (pending != null) {
                int result = steam.send(handle, pending);
                if (result == OK) pending = null;
                else check(result == LIMIT_EXCEEDED, "Unexpected send result " + result);
            }
            steam.receive(handle, data -> {
                try { channel.receive(data); }
                catch (IOException error) { throw new UncheckedIOException(error); }
            });
        }
        @Override public void close() { channel.dispose(); }
    }

    private final class Link {
        int listen, client, server, error;
        boolean clientReady, serverReady, helloSent, helloRead, readySent, readyRead;

        void event(Event event) {
            if (!(event instanceof Changed changed)) return;
            int handle = changed.handle();
            Info info = steam.info(handle);
            if (info == null) return;
            if (info.listen() == listen && info.state() == CONNECTING && server == 0) {
                check(steam.accept(handle), "Cannot accept loopback");
                server = handle;
            }
            if (handle != client && handle != server) return;
            if (info.state() == CONNECTED) {
                check((info.flags() & 4) == 0, "Unexpected internal Steam buffers");
                if (handle == client) clientReady = true;
                if (handle == server) serverReady = true;
            }
            if (info.state() == FAILED || info.state() == CLOSED) error = info.reason() == 0 ? -1 : info.reason();
        }

        String exchange(long start, Pipe host, Pipe guest) throws Exception {
            var room = new Protocol.Room(111, 222, UUID.randomUUID());
            while (System.nanoTime() - start < 16_000_000_000L) {
                steam.pump(this::event);
                if (error != 0) return (clientReady && serverReady ? "link_lost_" : "connect_failed_") + error;
                if (clientReady && serverReady) {
                    if (!helloSent) {
                        check(steam.send(client, Protocol.hello(room, "Guest")) == OK, "Cannot send HELLO");
                        helloSent = true;
                    }
                    if (!helloRead) steam.receive(server, data -> {
                        try { check("Guest".equals(Protocol.readHello(room, data)), "Broken HELLO"); }
                        catch (IOException error) { throw new UncheckedIOException(error); }
                        helloRead = true;
                    });
                    if (helloRead && !readySent) {
                        check(steam.send(server, Protocol.ready(room)) == OK, "Cannot send READY");
                        readySent = true;
                    }
                    if (!readyRead) steam.receive(client, data -> {
                        try { check(Protocol.readReply(room, data).accepted(), "READY rejected"); }
                        catch (IOException error) { throw new UncheckedIOException(error); }
                        readyRead = true;
                    });
                    if (readyRead) {
                        host.advance(steam, server);
                        guest.advance(steam, client);
                        if (host.received.size() >= PAYLOAD && guest.received.size() >= PAYLOAD) {
                            check(Arrays.equals(host.received.toByteArray(), guest.expected), "Corrupt client data");
                            check(Arrays.equals(guest.received.toByteArray(), host.expected), "Corrupt server data");
                            return "delivered";
                        }
                    }
                }
                Thread.sleep(2);
            }
            return "deadline";
        }

        void close() {
            if (client != 0) steam.drop(client,false);
            if (server != 0) steam.drop(server,false);
            if (listen != 0) steam.unlisten(listen);
        }
    }

    private void test(String scenario, int mask, PrintWriter writer) throws Exception {
        String hv = (mask & 8) > 0 ? "1" : "0", cv = (mask & 4) > 0 ? "1" : "0";
        String hf = (mask & 2) > 0 ? "1" : "0", cf = (mask & 1) > 0 ? "1" : "0";
        Link link = new Link();
        Process path = null;
        try (Memory addr = new Memory(32); Memory opts = new Memory(80);
             Pipe host = new Pipe(loop, 264); Pipe guest = new Pipe(loop, 480)) {
            opts.clear();
            intOption(opts, 0, 24, 2900);
            intOption(opts, 1, 25, 3200);
            intOption(opts, 2, 9, 2 * 1024 * 1024);
            intOption(opts, 3, 47, 2 * 1024 * 1024);
            int count = 4;
            int cap = Integer.getInteger("s2w.testMTU", NativeSteam.UDP_PAYLOAD);
            if (cap > 0) intOption(opts, count++, 32, cap);
            int port;
            try (DatagramSocket reservation = new DatagramSocket(0, LOOPBACK)) {
                port = reservation.getLocalPort();
            }
            lab.SteamAPI_SteamNetworkingIPAddr_SetIPv4(addr, 0x7f000001, (short)port);
            link.listen = lab.SteamAPI_ISteamNetworkingSockets_CreateListenSocketIP(sockets, addr, count, opts);
            check(link.listen != 0, "Steam UDP listener");
            path = new ProcessBuilder(TOOL,scenario,hv,cv,hf,cf,Integer.toString(port))
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            var input = path.inputReader();
            var first = input.readLine();
            check(first != null && first.startsWith("READY "), "Could not launch the local lab");
            int forwarder = Integer.parseInt(first.substring(6));
            lab.SteamAPI_SteamNetworkingIPAddr_SetIPv4(addr, 0x7f000001, (short)forwarder);
            long start = System.nanoTime();
            link.client = lab.SteamAPI_ISteamNetworkingSockets_ConnectByIPAddress(sockets, addr, count, opts);
            check(link.client != 0, "Steam UDP dial");
            String result = link.exchange(start, host, guest);
            long elapsed = (System.nanoTime() - start) / 1_000_000L;
            path.getOutputStream().close();
            check(path.waitFor(6, TimeUnit.SECONDS) && path.exitValue() == 0, "Test proxy failed");
            String raw = input.readLine();
            check(raw != null && raw.startsWith("COUNTS "), "Missing path metrics");
            String stats = raw.substring(7);
            int[] counts = Arrays.stream(stats.split(" ")).mapToInt(Integer::parseInt).toArray();
            String row = String.join(",",scenario,hv,cv,hf,cf,result,Long.toString(elapsed),
                    Integer.toString(Math.min(host.received.size(), guest.received.size())),stats.replace(' ', ','));
            System.out.println("LAB " + row);
            writer.println(row);
            writer.flush();
            if (BLOCKED.contains(scenario)) {
                check(!"delivered".equals(result) && !"deadline".equals(result), "Steam should report a path failure");
                if (scenario.equals("cut")) check(link.readyRead, "Cut happened before session admission");
                check(counts[1] + counts[8] + counts[9] > 0, "Fault injection inactive");
            } else {
                check(result.equals("delivered") && counts[0] > 0, "Path failed " + scenario + ": " + result);
                if (scenario.equals("standard")) {
                    check((counts[4] > 0) == hv.equals("1") && (counts[5] > 0) == cv.equals("1"), "Inactive tunnel");
                    check((counts[6] > 0) == hf.equals("1") && (counts[7] > 0) == cf.equals("1"), "Inactive filter");
                }
                if (scenario.equals("loss")) check(counts[1] > 0 && counts[2] > 0 && counts[3] > 0, "Loss case inactive");
                if (scenario.equals("flap")) check(counts[1] > 0, "Outage not injected");
                if (Set.of("switch","restricted","symmetric","double").contains(scenario))
                    check(counts[10] == 2,"Mapping did not change");
            }
        } finally {
            link.close();
            if (path != null && path.isAlive()) {
                path.destroy();
                if (!path.waitFor(3,TimeUnit.SECONDS)) path.destroyForcibly();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var root = Path.of("").toAbsolutePath();
        try (var steam = NativeSteam.open(root);
             var writer = new PrintWriter(Files.newBufferedWriter(root.resolve("network.csv")))) {
            check(steam.status().appId() == 480, "Wrong AppID");
            var matrix = new NetworkMatrix(steam, SteamLibrary.load(root), SteamLibrary.libraryPath(root));
            try {
                writer.println(HEADER);
                if (args.length != 0) {
                    for (String name : args) matrix.test(name, 15, writer);
                } else {
                    for (int mask=0; mask<16; mask++) matrix.test("standard",mask,writer);
                    for (String name : List.of("restricted","symmetric","double","loss","lag","flap","switch",
                            "no-host-egress","no-client-egress","closed","cut","standard","mtu")) {
                        matrix.test(name,15,writer);
                    }
                }
            } finally {
                matrix.loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
            }
            System.out.println("PASS Steam UDP path checks");
        }
    }
}
