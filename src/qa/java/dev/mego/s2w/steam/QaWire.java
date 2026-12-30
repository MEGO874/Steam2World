package dev.mego.s2w.steam;

import dev.mego.s2w.session.Protocol;
import dev.mego.s2w.transport.ByteQueue;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * QA-only two-JVM fixture. The host uses a real private Steam lobby and ConnectP2P to itself.
 * Only the second identity, lobby membership and the route notification are synthetic.
 * The outer end of the Steam self-connection reaches the other test JVM over a one-use loopback pipe.
 */
public final class QaWire implements Steam {
    public static final long GUEST = 99264480;
    private static final int LISTENER = 111, HANDLE = 222;
    private final NativeSteam real;
    private final Path root;
    private final Queue<Event> events = new ArrayDeque<>();
    private final BlockingQueue<byte[]> received = new ArrayBlockingQueue<>(4096);
    private final Map<String, String> metadata = new HashMap<>();
    private final boolean host;
    private final long owner;
    private long lobby;
    private ServerSocket server;
    private Socket pipe;
    private DataOutputStream out;
    private volatile boolean disconnected;
    private volatile boolean admitted;
    private int listener, client, accepted;
    private boolean connected;
    private boolean lost;
    private boolean notified;
    private volatile boolean played;
    private volatile int closeReason;
    private int state = CONNECTING;
    private String secret;
    private byte[] retry;

    public QaWire(Path root, boolean host) throws Exception {
        this.root = root;
        this.host = host;
        if (host) {
            real = NativeSteam.open(root.resolve("host"));
            owner = real.status().user();
        } else {
            real = null;
            String[] config = Files.readString(root.resolve("port")).split(" ");
            pipe = new Socket(InetAddress.getLoopbackAddress(), Integer.parseInt(config[0]));
            pipe.setSoTimeout(20000);
            out = new DataOutputStream(pipe.getOutputStream());
            out.writeUTF(config[1]);
            out.flush();
            var input = new DataInputStream(pipe.getInputStream());
            lobby = input.readLong();
            owner = input.readLong();
            for (String key : List.of("s2w_protocol", "s2w_session", "s2w_host")) metadata.put(key, input.readUTF());
            readLoop(input);
        }
    }

    private void readLoop(DataInputStream input) {
        Thread.ofVirtual().start(() -> {
            try {
                for (;;) {
                    int size = input.readUnsignedShort();
                    if (size == 0) { // Only in the local test pipe, never in Steam messages.
                        if (host) {
                            played = true;
                            continue;
                        }
                        closeReason = input.readInt();
                        disconnected = true;
                        break;
                    }
                    if (size > ByteQueue.SLICE) throw new IOException("Invalid frame");
                    byte[] bytes = new byte[size];
                    input.readFully(bytes);
                    received.put(bytes);
                }
            } catch (Exception e) {
                disconnected = true;
            }
        });
    }

    private void write(byte[] bytes) {
        try {
            out.writeShort(bytes.length);
            out.write(bytes);
            out.flush();
        } catch (IOException e) {
            disconnected = true;
        }
    }

    private void offerGuest() {
        try {
            secret = UUID.randomUUID().toString();
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            server.setSoTimeout(1);
            Files.writeString(root.resolve("port"), server.getLocalPort() + " " + secret);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void checkGuest() throws IOException {
        try { pipe = server.accept(); } catch (SocketTimeoutException wait) { return; }
        pipe.setSoTimeout(20000);
        var input = new DataInputStream(pipe.getInputStream());
        if (!input.readUTF().equals(secret)) throw new IOException("Invalid QA instance");
        server.close();
        pipe.setTcpNoDelay(true);
        out = new DataOutputStream(pipe.getOutputStream());
        out.writeLong(lobby);
        out.writeLong(owner);
        for (String key : List.of("s2w_protocol", "s2w_session", "s2w_host")) out.writeUTF(real.get(lobby, key));
        out.flush();
        readLoop(input);
        client = real.connect(owner);
        if (client == 0) throw new IOException("Steam self-dial unavailable");
    }

    private void connection(int handle) {
        Info info = real.info(handle);
        if (info == null || info.remote() != owner || client == 0) return;
        if (info.state() == CLOSED || info.state() == FAILED) {
            disconnected = true;
            return;
        }
        if (handle == client) {
            connected = info.state() == CONNECTED;
            return;
        }
        if (info.listen() != listener) return;
        if (info.state() == CONNECTING && accepted == 0) accepted = handle;
        if (handle != accepted) return;
        if (info.state() == CONNECTED && ((info.flags() & 4) == 0 || (info.flags() & 3) != 0))
            throw new IllegalStateException("Expected a local Steam self-connection");
        state = info.state();
        events.add(new Changed(HANDLE));
    }

    @Override public void pump(Consumer<Event> sink) {
        if (host) {
            real.pump(e -> {
                if (e instanceof Call c && c.kind() == CREATE) { lobby = c.lobby(); sink.accept(c); }
                else if (e instanceof Shutdown) sink.accept(e);
                else if (e instanceof Changed change) connection(change.handle());
            });
            if (server != null && pipe == null) {
                try { checkGuest(); } catch (IOException e) { throw new UncheckedIOException(e); }
            }
            if (connected && admitted && state == CONNECTED && !disconnected) {
                real.receive(client, this::write);
                for (int i = 0; i < 16; i++) {
                    if (retry == null) retry = received.poll();
                    if (retry == null) break;
                    int status = real.send(client, retry);
                    if (status == LIMIT_EXCEEDED) break;
                    if (status != OK) throw new IllegalStateException("Steam self-dial send " + status);
                    retry = null;
                }
            }
        }
        while (!events.isEmpty()) sink.accept(events.remove());
        if (disconnected && state != CLOSED) {
            state = CLOSED;
            sink.accept(new Changed(HANDLE));
        }
    }

    public void timeout() {
        if (host || lost) return;
        lost = true;
        state = FAILED;
        events.add(new Changed(HANDLE));
    }

    public long lobby() { return lobby; }
    public long hostId() { return owner; }
    public boolean gone() { return disconnected; }
    public boolean played() { return played; }
    public void notifyPlay() {
        if (!host && !notified) {
            notified = true;
            write(new byte[0]);
        }
    }
    @Override public Status status() { return host ? real.status() : new Status(GUEST, 480, true, 100, 100); }
    @Override public List<Friend> friends() { return List.of(new Friend(host ? GUEST : owner, "QA friend", lobby)); }
    @Override public String name(long user) { return "QA friend"; }
    @Override public boolean isFriend(long user) { return user == (host ? GUEST : owner); }
    @Override public long create(int privacy, int max) { return real.create(PRIVATE, max); }
    @Override public long join(long id) { events.add(new Call(1, JOIN, id, OK)); return 1; }
    @Override public void leave(long id) { if (host) real.leave(id); }
    @Override public boolean invite(long id, long friend) { return friend == GUEST; }
    @Override public boolean put(long id, String key, String value) {
        boolean ok = real.put(id, key, value);
        if (ok && Protocol.TAG.equals(value)) offerGuest();
        return ok;
    }
    @Override public String get(long id, String key) { return host ? real.get(id, key) : metadata.getOrDefault(key, ""); }
    @Override public void requestData(long lobby) {}
    @Override public long owner(long id) { return host ? real.owner(id) : owner; }
    @Override public boolean member(long id, long user) { return id == lobby && (user == GUEST || user == owner); }
    @Override public void seal(long id) { if (host) real.seal(id); }
    @Override public int listen() {
        listener = real.listen();
        return listener == 0 ? 0 : LISTENER;
    }
    @Override public void unlisten(int handle) {
        releasePair();
        if (listener != 0) real.unlisten(listener);
        listener = 0;
    }
    @Override public int connect(long id) { state = CONNECTED; events.add(new Changed(HANDLE)); return HANDLE; }
    @Override public boolean accept(int handle) {
        admitted = accepted != 0 && real.accept(accepted);
        if (admitted) org.slf4j.LoggerFactory.getLogger("S2W-QA").info("PASS Steam ConnectP2P to self and AcceptConnection");
        return admitted;
    }
    @Override public Info info(int handle) {
        return new Info(host ? GUEST : owner, host ? LISTENER : 0, state, 16, lost ? 5003 : closeReason);
    }
    @Override public int send(int handle, byte[] data) {
        if (host) return real.send(accepted, data);
        write(data);
        return OK;
    }
    @Override public void receive(int handle, Consumer<byte[]> messages) {
        if (host) real.receive(accepted, messages);
        else for (int i = 0; i < 16; i++) {
            byte[] data = received.poll();
            if (data == null) return;
            messages.accept(data);
        }
    }
    // Close both ends of the QA self-connection before destroying the real listen socket.
    // CloseListenSocket also invalidates accepted handles, so closing them later is unsafe.
    private void releasePair() {
        connected = false;
        if (accepted != 0) {
            real.drop(accepted, false);
            accepted = 0;
        }
        if (client != 0) {
            real.drop(client, false);
            client = 0;
        }
    }

    @Override public void drop(int handle, boolean linger, int reason) {
        state = CLOSED;
        releasePair();
        try {
            if (host && !disconnected && out != null && !pipe.isOutputShutdown()) {
                out.writeShort(0);
                out.writeInt(reason);
                out.flush();
                pipe.shutdownOutput();
                return;
            }
            if (pipe != null) pipe.close();
        } catch (IOException ignored) {}
    }
    @Override public void close() {
        drop(HANDLE, false);
        try {
            if (pipe != null) pipe.close();
            if (server != null) server.close();
            if (host) Files.deleteIfExists(root.resolve("port"));
        } catch (IOException ignored) {}
        unlisten(LISTENER);
        if (real != null) real.close();
    }
}
