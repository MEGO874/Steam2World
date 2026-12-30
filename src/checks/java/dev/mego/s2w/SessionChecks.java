package dev.mego.s2w;

import dev.mego.s2w.session.*;
import dev.mego.s2w.steam.Steam;
import dev.mego.s2w.transport.S2wChannel;
import io.netty.buffer.Unpooled;
import io.netty.channel.EventLoopGroup;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static dev.mego.s2w.SelfTest.check;
import static dev.mego.s2w.session.SessionView.Phase.*;
import static dev.mego.s2w.steam.Steam.*;

/** Deterministic event, packet and time injection. No Steam account, network or game required. */
final class SessionChecks {
    static final long HOST = 10001, GUEST = 20002, LOBBY = 30003;
    static final int LISTENER = 7, HANDLE = 9;

    static final class Target implements Endpoint {
        final EventLoopGroup group;
        Permit permit;
        S2wChannel channel;
        String reason;
        String denial;
        CompletableFuture<S2wChannel> delayed;
        Target(EventLoopGroup group) { this.group = group; }
        @Override public boolean active() { return reason == null; }
        @Override public void closed(String reason) { this.reason = reason; }
        @Override public CompletableFuture<S2wChannel> attach(Permit permit) {
            this.permit = permit;
            if (denial != null) return CompletableFuture.failedFuture(new Refused(denial));
            if (delayed != null) return delayed;
            channel = new S2wChannel(S2wChannel.LocalEndpoint.INSTANCE);
            group.register(channel).syncUninterruptibly();
            return CompletableFuture.completedFuture(channel);
        }
    }

    static final class Wire implements Steam {
        final long me;
        final Map<String, String> data = new HashMap<>();
        final Queue<Event> events = new ArrayDeque<>();
        final Queue<byte[]> inbound = new ArrayDeque<>();
        final List<byte[]> sent = new ArrayList<>();
        final List<Long> left = new ArrayList<>();
        long time = 4000;
        long host = HOST;
        int privacy, acceptCount, dropped, flags = 16, state = CONNECTING, pressure;
        boolean friend = true, guestMember = true, loggedOn = true, sealed, stopped, failSeal;
        int scans;
        long ticket;
        int endCode;
        Wire(long id) { me = id; }
        @Override public Status status() { return new Status(me, 480, loggedOn, 100, 100); }
        @Override public void pump(Consumer<Event> out) {
            while (!events.isEmpty()) out.accept(events.remove());
        }
        @Override public List<Friend> friends() {
            scans++;
            return List.of(new Friend(me == GUEST ? HOST : GUEST, "Friend", LOBBY));
        }
        @Override public String name(long user) { return "Friend"; }
        @Override public boolean isFriend(long user) { return friend && user == (me == HOST ? GUEST : HOST); }
        @Override public long create(int privacy, int maxPlayers) {
            check(maxPlayers == 8, "Lobby size");
            this.privacy = privacy;
            events.add(new Call(++ticket, CREATE, LOBBY, OK));
            return ticket;
        }
        @Override public long join(long lobby) {
            events.add(new Call(++ticket, JOIN, lobby, OK));
            return ticket;
        }
        @Override public void leave(long lobby) { left.add(lobby); }
        @Override public boolean invite(long lobby, long friend) { return friend == GUEST && lobby == LOBBY; }
        @Override public boolean put(long lobby, String key, String value) { data.put(key, value); return true; }
        @Override public String get(long lobby, String key) { return data.getOrDefault(key, ""); }
        @Override public void requestData(long lobby) {}
        @Override public long owner(long lobby) { return host; }
        @Override public boolean member(long lobby, long user) { return user == HOST || user == GUEST && guestMember; }
        @Override public void seal(long lobby) {
            if (failSeal) throw new IllegalStateException("injected SDK seal failure");
            sealed = true;
        }
        @Override public int listen() { return LISTENER; }
        @Override public void unlisten(int handle) { stopped = true; }
        @Override public int connect(long host) { signal(CONNECTED); return HANDLE; }
        @Override public boolean accept(int handle) { acceptCount++; return true; }
        @Override public Info info(int handle) {
            return new Info(me == HOST ? GUEST : HOST, me == HOST ? LISTENER : 0, state, flags, endCode);
        }
        @Override public int send(int handle, byte[] data) {
            if (pressure-- > 0) return LIMIT_EXCEEDED;
            sent.add(data);
            return OK;
        }
        @Override public void receive(int handle, Consumer<byte[]> messages) {
            while (!inbound.isEmpty()) messages.accept(inbound.remove());
        }
        @Override public void drop(int handle, boolean linger, int reason) { dropped++; }
        @Override public void close() {}
        void signal(int next) { state = next; events.add(new Changed(HANDLE)); }
        void seedLobby() {
            data.put("s2w_protocol", Protocol.TAG);
            data.put("s2w_host", Long.toString(HOST));
            data.put("s2w_session", UUID.randomUUID().toString());
        }
        Protocol.Room room() { return new Protocol.Room(LOBBY, HOST, UUID.fromString(data.get("s2w_session"))); }
        SessionEngine session() { return new SessionEngine(this, () -> time); }
    }

    static void host(EventLoopGroup group) throws Exception {
        Wire wire = new Wire(HOST);
        var host = new Target(group);
        var s = wire.session();
        s.host(host, true);
        s.tick(true);
        check(s.view().hosting() && s.view().lobby() == LOBBY && wire.privacy == PRIVATE, "Not private");
        wire.signal(Steam.CONNECTING);
        s.tick(true);
        check(wire.dropped == 1 && wire.acceptCount == 0, "Uninvited member admitted by code");
        s.invite(GUEST);
        wire.friend = false;
        wire.signal(Steam.CONNECTING);
        s.tick(true);
        check(wire.dropped == 2 && wire.acceptCount == 0, "Former friend admitted");
        wire.friend = true;
        wire.guestMember = false;
        wire.signal(Steam.CONNECTING);
        s.tick(true);
        check(wire.acceptCount == 0, "Invited non-member admitted");
        wire.time += 1300;
        s.tick(true);
        check(wire.dropped == 3, "Offer did not expire");
        wire.guestMember = true;
        wire.signal(Steam.CONNECTING);
        s.tick(true);
        check(wire.acceptCount == 1, "Invited member rejected");
        wire.signal(CONNECTED);
        wire.inbound.add(Protocol.hello(wire.room(), "Guest"));
        s.tick(true);
        check(host.permit.valid() && host.permit.remote() == GUEST && host.permit.name().equals("Guest"), "Binding");
        s.tick(true);
        check(s.view().guests().size() == 1 && Protocol.readReply(wire.room(), wire.sent.getFirst()).accepted(), "READY");
        byte[] payload = new byte[]{10, 20, 30};
        host.channel.writeAndFlush(Unpooled.wrappedBuffer(payload)).sync();
        wire.pressure = 2;
        s.tick(true);
        s.tick(true);
        check(wire.sent.size() == 1, "Pressure ignored");
        s.tick(true);
        check(wire.sent.size() == 2 && Arrays.equals(wire.sent.getLast(), payload), "Lost or duplicated retry");
        s.kick(GUEST);
        check(!host.permit.valid() && s.view().guests().isEmpty(), "Kick did not revoke");
        wire.signal(Steam.CONNECTING);
        s.tick(true);
        check(wire.acceptCount == 1, "Kicked peer returned");
        s.invite(GUEST);
        wire.signal(Steam.CONNECTING);
        s.tick(true);
        check(wire.acceptCount == 2, "Explicit reinvite failed");
        s.stop("closed");
        check(wire.sealed && wire.stopped && wire.left.equals(List.of(LOBBY)) && !host.active(), "Unpublish");
        System.out.println("PASS invite gate, membership race, friend removal, kick/reinvite, SDK backpressure, cleanup");
    }

    static void guest(EventLoopGroup group) throws Exception {
        Wire wire = new Wire(GUEST);
        wire.seedLobby();
        var target = new Target(group);
        var s = wire.session();
        wire.events.add(new Invite(LOBBY, 999));
        s.tick(true);
        check(s.view().invitation() == null, "Stranger invite");
        check(s.view().friends().getFirst().lobby() == LOBBY, "Compatible lobby hidden");
        wire.events.add(new Invite(LOBBY, HOST));
        s.tick(true);
        check(s.view().invitation().friend() == HOST, "Friend invite missing");
        s.join(target, LOBBY, HOST, "Guest");
        s.tick(true);
        check(s.view().phase() == SessionView.Phase.CONNECTING && s.view().invitation() == null, "Guest did not dial");
        check(Protocol.readHello(wire.room(), wire.sent.getFirst()).equals("Guest"), "Guest hello");
        wire.inbound.add(Protocol.ready(wire.room()));
        s.tick(true);
        s.tick(true);
        check(s.view().phase() == LINKED && target.permit.remote() == HOST, "Guest not linked");
        wire.host = GUEST;
        wire.time += 751;
        s.tick(true);
        check(s.view().phase() == IDLE && !target.permit.valid() && target.reason.equals("host_left"), "Migrated host trusted");
        check(wire.left.equals(List.of(LOBBY)), "Missing lobby cleanup");

        Wire late = new Wire(GUEST);
        var join = late.session();
        late.events.add(new Call(999, JOIN, LOBBY, OK));
        late.signal(Steam.CONNECTING);
        join.tick(false);
        check(late.left.isEmpty() && late.dropped == 0, "Interfered with an unrelated Steam callback");
        join.join(new Target(group), LOBBY, HOST, "Guest");
        join.stop("closed");
        join.tick(true);
        check(late.left.equals(List.of(LOBBY)), "Late join not released");
        late.seedLobby();
        late.data.put("s2w_protocol", "different_game");
        var wrong = new Target(group);
        join.join(wrong, LOBBY, HOST, "Guest");
        join.tick(true);
        check("incompatible".equals(wrong.reason) && late.sent.isEmpty(), "Incompatible Spacewar lobby");
        join.refresh();
        join.tick(true);
        check(join.view().friends().getFirst().lobby() == 0, "Incompatible Spacewar lobby listed");
        late.events.add(new Invite(LOBBY, HOST));
        join.tick(true);
        check(join.view().invitation() == null, "Invite to another game");
        late.seedLobby();
        late.events.add(new Invite(LOBBY, HOST));
        join.tick(true);
        var original = join.view().invitation();
        check(original != null, "Invitation lost");
        late.events.add(new Invite(LOBBY + 1, HOST));
        join.tick(true);
        join.dismiss(original);
        check(join.view().invitation().lobby() == LOBBY + 1, "A stale prompt cleared the next invite");
        late.time += 121000;
        join.tick(true);
        check(join.view().invitation() == null, "Expired invitation retained");
        System.out.println("PASS friend invitation, guest login, owner change, late completion and incompatible lobby");
    }

    static void reject(EventLoopGroup group) throws Exception {
        for (int flags : new int[]{0, 12, 17, 18, 19}) {
            var wire = new Wire(HOST);
            var target = new Target(group);
            var s = wire.session();
            s.host(target, false);
            s.tick(true);
            check(wire.privacy == FRIENDS, "Wrong lobby type");
            wire.flags = flags;
            wire.signal(Steam.CONNECTING);
            s.tick(true);
            wire.signal(CONNECTED);
            s.tick(true);
            check(wire.acceptCount == 1 && wire.dropped == 1 && target.permit == null, "Untrusted route admitted");
            s.stop("closed");
        }
        for (String failure : List.of("name", "profile", "pending", "stale", "offline", "overload")) {
            var wire = new Wire(HOST);
            var target = new Target(group);
            var s = wire.session();
            s.host(target, false);
            s.tick(true);
            wire.signal(Steam.CONNECTING);
            s.tick(true);
            wire.signal(CONNECTED);
            var room = failure.equals("stale") ? new Protocol.Room(LOBBY, HOST, UUID.randomUUID()) : wire.room();
            wire.inbound.add(Protocol.hello(room, "Guest"));
            if (failure.equals("pending")) target.delayed = new CompletableFuture<>();
            if (failure.equals("name") || failure.equals("profile")) target.denial = failure;
            if (failure.equals("overload")) wire.pressure = 100;
            s.tick(true);
            s.tick(true);
            switch (failure) {
                case "pending" -> {
                    var waiting = new CompletableFuture<Void>();
                    target.permit.cancelOnRevoke(waiting);
                    s.kick(GUEST);
                    check(waiting.isCancelled(), "Registration outlived the admission");
                    var late = new CompletableFuture<Void>();
                    target.permit.cancelOnRevoke(late);
                    check(late.isCancelled(), "Reused expired admission");
                    var delayed = new S2wChannel(S2wChannel.LocalEndpoint.INSTANCE);
                    target.delayed.complete(delayed);
                    check(!delayed.isOpen() && !target.permit.valid(), "Cancelled admission survived");
                }
                case "offline" -> {
                    wire.loggedOn = false;
                    wire.time += 800;
                    s.tick(true);
                    wire.time += 5100;
                    s.tick(true);
                    check("steam_offline".equals(target.reason) && !target.permit.valid(), "Steam disconnect");
                }
                case "overload" -> {
                    wire.time += 13000;
                    s.tick(true);
                    check(!target.permit.valid() && wire.sent.isEmpty(), "Backpressure timeout");
                }
                default -> {
                    var reply = Protocol.readReply(wire.room(), wire.sent.getFirst());
                    check(!reply.accepted() && reply.reason().equals(failure.equals("stale") ? "protocol" : failure),
                            "Invalid rejection");
                }
            }
            check(wire.dropped == 1 && s.view().guests().isEmpty(), "Rejected channel retained");
            s.stop("closed");
        }
        System.out.println("PASS relay requirement, stale session, profile refusal, late registration, lost Steam, stall timeout");
    }

    static void failures(EventLoopGroup group) {
        check("connect_timeout".equals(SteamFailure.connection(5003, true)), "Initial timeout reason");
        check("link_timeout".equals(SteamFailure.connection(5003, false)), "Active timeout reason");
        check("full".equals(SteamFailure.lobby(4, false)), "Lobby capacity");
        check("rate_limit".equals(SteamFailure.lobby(15, false)), "Join throttled");
        check("steam_offline".equals(SteamFailure.lobby(21, true)), "Not signed in");
        check("steam_rights".equals(SteamFailure.lobby(15, true)), "No rights to create lobby");
        check("access".equals(SteamFailure.lobby(3, false)), "Lobby denial");
        check("steam_offline".equals(SteamFailure.lobby(3, true)), "Create vs join result");
        for (String reason : List.of("host_left", "kicked", "access", "full", "name", "profile", "registry",
                "protocol", "overload")) {
            check(reason.equals(SteamFailure.connection(SteamFailure.closeCode(reason), true)), "Close reason " + reason);
        }
        var wire = new Wire(GUEST);
        var engine = wire.session();
        var guest = new Target(group);
        wire.seedLobby();
        engine.join(guest, LOBBY, HOST, "Guest");
        engine.tick(true);
        wire.inbound.add(Protocol.ready(wire.room()));
        engine.tick(true);
        engine.tick(true);
        wire.endCode = 5003;
        wire.signal(FAILED);
        engine.tick(true);
        check("link_timeout".equals(guest.reason) && guest.reason.equals(guest.permit.endReason()),
                "Lost transport cause");
        check(engine.view().phase() == IDLE && wire.dropped == 1, "Peer leaked after interruption");
        wire.endCode = 0;
        wire.seedLobby();
        var retry = new Target(group);
        engine.join(retry, LOBBY, HOST, "Guest");
        engine.tick(true);
        wire.inbound.add(Protocol.ready(wire.room()));
        engine.tick(true);
        engine.tick(true);
        check(engine.view().phase() == LINKED && retry.permit.valid(), "Retry failed");
        engine.stop("closed");
        check(wire.dropped == 2 && !retry.permit.valid(), "Retry leaked");
        System.out.println("PASS network errors, rejection codes, loss and reconnect");
    }

    static void cleanup(EventLoopGroup group) throws Exception {
        var wire = new Wire(HOST);
        var engine = wire.session();
        engine.tick(false);
        check(wire.scans == 0, "Friends polled outside the Steam menu");
        var target = new Target(group);
        engine.host(target, false);
        engine.tick(true);
        check(wire.scans == 1, "Friends missing from menu");
        engine.invite(GUEST);
        wire.time += 6000;
        engine.tick(false);
        check(engine.view().notice().equals("hosting") && wire.scans == 1, "Transient message never expired");
        wire.signal(Steam.CONNECTING);
        engine.tick(false);
        wire.signal(CONNECTED);
        wire.inbound.add(Protocol.hello(wire.room(), "Guest"));
        engine.tick(false);
        engine.tick(false);
        wire.failSeal = true;
        engine.stop("closed");
        target.channel.closeFuture().sync();
        check(!target.active() && !target.permit.valid() && wire.dropped == 1 && wire.stopped &&
                wire.left.equals(List.of(LOBBY)) && engine.shutdownRequested(), "SDK error left the world open");
        engine.stop("closed");
        check(wire.dropped == 1 && wire.left.size() == 1, "Repeated cleanup");
        System.out.println("PASS bounded friend polling, notice lifetime, native cleanup failure and double stop");
    }

    static void run(EventLoopGroup group) throws Exception {
        cleanup(group);
        host(group);
        guest(group);
        reject(group);
        failures(group);
    }
}
