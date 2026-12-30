package dev.mego.s2w.session;

import dev.mego.s2w.steam.Steam;
import dev.mego.s2w.transport.S2wChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;
import static dev.mego.s2w.session.SessionView.Phase.*;

/** A single-threaded state machine shared by the real SDK adapter and deterministic integration tests. */
public final class SessionEngine {
    private static final Logger LOG = LoggerFactory.getLogger("Steam2World");
    private static final int MAX_GUESTS = 7;
    private static final String KEY = "s2w_protocol", SESSION = "s2w_session", HOST = "s2w_host";
    private static final Set<String> NORMAL_END = Set.of("closed", "disconnected", "kicked");
    private static final Set<String> REJECTIONS = Set.of("name", "busy", "closed", "profile", "full", "access", "protocol", "registry");

    private enum Stage { OFFER, DIALING, WAIT_HELLO, WAIT_READY, ATTACHING, STREAM }
    private static final class Peer {
        final int handle;
        final long remote;
        Stage stage;
        long deadline;
        String name;
        Permit permit;
        CompletableFuture<S2wChannel> attaching;
        S2wChannel channel;
        byte[] pending;
        long blockedSince;
        Peer(int handle, long remote, Stage stage, long deadline) {
            this.handle = handle;
            this.remote = remote;
            this.stage = stage;
            this.deadline = deadline;
        }
    }

    private final Steam api;
    private final LongSupplier clock;
    private final Map<Integer, Peer> peers = new LinkedHashMap<>();
    private final LinkedHashSet<Long> cancelledCalls = new LinkedHashSet<>();
    private final Set<Long> blocked = new HashSet<>();
    private final Set<Long> invited = new HashSet<>();
    private Steam.Status status;
    private final long local;
    private SessionView.Phase phase = IDLE;
    private String notice = "idle";
    private long noticeUntil;
    private SessionView.Invitation invitation;
    private List<Steam.Friend> friends = List.of();
    private long nextRefresh, nextFriends, offlineSince, inviteExpires;
    private final Map<Long, Long> metadataRequests = new HashMap<>();
    private Endpoint endpoint;
    private boolean hosting, privateRoom;
    private int listener;
    private Protocol.Room room;
    private long pendingCall, pendingLobby, expectedHost, deadline;
    private String guestName;
    private boolean shutdown;

    public SessionEngine(Steam api, LongSupplier clock) {
        this.api = api;
        this.clock = clock;
        status = api.status();
        local = status.user();
        if (!status.loggedOn() || local == 0) throw new IllegalStateException("Steam offline");
    }

    private long now() { return clock.getAsLong(); }

    public SessionView view() {
        var guests = peers.values().stream()
                .filter(p -> hosting && p.stage == Stage.STREAM)
                .map(p -> new SessionView.Guest(p.remote, p.name)).toList();
        String display = notice;
        if (!status.loggedOn()) display = "lost_auth";
        else if ((phase == IDLE || phase == HOSTING) && (status.relay() <= -100 || status.auth() <= -100))
            display = "relay_unavailable";
        return new SessionView(phase, display, room == null ? 0 : room.id(), status.relay(), status.auth(),
                status.appId(), !hosting || privateRoom, friends, guests, invitation);
    }

    public boolean shutdownRequested() { return shutdown; }
    public void dismiss(SessionView.Invitation shown) {
        if (shown.equals(invitation)) invitation = null;
    }

    private void notifyUser(String key) {
        notice = key;
        noticeUntil = now() + 5000;
    }

    public void refresh() { nextFriends = 0; }

    private boolean begin(Endpoint target, boolean host) {
        if (shutdown || !status.loggedOn()) {
            target.closed("steam_offline");
            return false;
        }
        if (endpoint != null || !target.active()) {
            target.closed("busy");
            return false;
        }
        endpoint = target;
        invitation = null;
        noticeUntil = 0;
        hosting = host;
        deadline = now() + 25000;
        notice = host ? "opening" : "joining";
        phase = host ? OPENING : JOINING;
        return true;
    }

    public void host(Endpoint target, boolean inviteOnly) {
        if (!begin(target, true)) return;
        privateRoom = inviteOnly;
        pendingCall = api.create(inviteOnly ? Steam.PRIVATE : Steam.FRIENDS, MAX_GUESTS + 1);
        if (pendingCall == 0) stop("lobby_error");
    }

    public void join(Endpoint target, long lobby, long friend, String name) {
        if (!begin(target, false)) return;
        if (!Protocol.validName(name)) { stop("bad_profile"); return; }
        if (lobby == 0 || (friend != 0 && !api.isFriend(friend))) { stop("access"); return; }
        guestName = name;
        expectedHost = friend;
        pendingLobby = lobby;
        pendingCall = api.join(lobby);
        if (pendingCall == 0) stop("lobby_error");
    }

    public void invite(long id) {
        if (phase != HOSTING || !api.isFriend(id)) return;
        if (api.invite(room.id(), id)) {
            invited.add(id);
            blocked.remove(id);
            notifyUser("invited");
        } else notifyUser("invite_failed");
    }

    public void kick(long id) {
        if (phase != HOSTING) return;
        blocked.add(id);
        invited.remove(id);
        for (Peer p : List.copyOf(peers.values())) if (p.remote == id) remove(p, false, "kicked");
        notifyUser("removed");
    }

    public void tick(boolean browsing) {
        api.pump(this::event);
        long time = now();
        if (shutdown) { stop("steam_offline"); return; }
        if (noticeUntil != 0 && time >= noticeUntil) {
            notice = hosting ? "hosting" : "idle";
            noticeUntil = 0;
        }
        if (time >= nextRefresh) {
            nextRefresh = time + 750;
            status = api.status();
            if (status.user() != local) { stop("steam_offline"); shutdown = true; return; }
            if (!status.loggedOn()) {
                if (offlineSince == 0) offlineSince = time;
                if (time - offlineSince > 5000 && endpoint != null) stop("steam_offline");
            } else offlineSince = 0;
            if (room != null && status.loggedOn()) validateRoom();
            if (invitation != null && (time >= inviteExpires || !api.isFriend(invitation.friend()))) invitation = null;
        }
        if (browsing && (phase == IDLE || phase == HOSTING) && time >= nextFriends && status.loggedOn()) {
            nextFriends = time + 5000;
            friends = discover(time);
        }
        if (endpoint == null) return;
        if (!endpoint.active()) { stop("closed"); return; }
        if (pendingCall != 0 && time >= deadline) { stop("timeout"); return; }
        if (phase == JOINING && pendingCall == 0) {
            resolveLobby();
            if (phase == JOINING && time >= deadline) stop("incompatible");
        }
        for (Peer p : List.copyOf(peers.values())) {
            if (peers.get(p.handle) != p) continue;
            try {
                service(p, time);
            } catch (RuntimeException e) {
                LOG.warn("S2W peer stopped during {}", p.stage, e);
                finishPeer(p, "protocol");
            }
        }
    }

    /** Shared test AppIDs also contain unrelated games. Only list a friend's own compatible world. */
    private List<Steam.Friend> discover(long time) {
        metadataRequests.values().removeIf(expiry -> time >= expiry);
        List<Steam.Friend> result = new ArrayList<>();
        for (Steam.Friend friend : api.friends()) {
            long id = friend.lobby();
            if (id != 0 && !hosting) {
                if (!metadataRequests.containsKey(id)) {
                    api.requestData(id);
                    metadataRequests.put(id, time + 15000);
                }
                if (!Protocol.TAG.equals(api.get(id, KEY)) ||
                        !Long.toUnsignedString(friend.id()).equals(api.get(id, HOST))) id = 0;
            } else id = 0;
            result.add(new Steam.Friend(friend.id(), friend.name(), id));
        }
        return List.copyOf(result);
    }

    private void event(Steam.Event event) {
        switch (event) {
            case Steam.Call call -> completed(call);
            case Steam.Changed changed -> changed(changed.handle());
            case Steam.Invite invite -> {
                if (endpoint == null && invite.lobby() != 0 && invite.friend() != 0 && api.isFriend(invite.friend())) {
                    // Private lobbies may only disclose metadata after JoinLobby. Never prompt for a known mismatch.
                    String tag = api.get(invite.lobby(), KEY);
                    String creator = api.get(invite.lobby(), HOST);
                    if ((!tag.isEmpty() && !Protocol.TAG.equals(tag)) ||
                            (!creator.isEmpty() && !creator.equals(Long.toUnsignedString(invite.friend())))) return;
                    invitation = new SessionView.Invitation(invite.lobby(), invite.friend(), api.name(invite.friend()));
                    inviteExpires = now() + 120000;
                }
            }
            case Steam.Shutdown ignored -> shutdown = true;
        }
    }

    private void completed(Steam.Call call) {
        if (pendingCall == 0 || call.ticket() != pendingCall || call.kind() != (hosting ? Steam.CREATE : Steam.JOIN)) {
            // Late completion after cancellation. Do not leave a newer attempt at the same lobby.
            if (cancelledCalls.remove(call.ticket()) && call.result() == Steam.OK && call.lobby() != 0 &&
                    call.lobby() != pendingLobby &&
                    (room == null || room.id() != call.lobby())) api.leave(call.lobby());
            return;
        }
        pendingCall = 0;
        if (call.result() != Steam.OK || call.lobby() == 0) {
            String reason = SteamFailure.lobby(call.result(), hosting);
            LOG.warn("Steam lobby operation failed, phase={}, code={}, reason={}", phase, call.result(), reason);
            stop(reason);
            return;
        }
        if (!hosting) {
            if (call.lobby() != pendingLobby) { api.leave(call.lobby()); stop("lobby_error"); return; }
            deadline = now() + 5000;
            resolveLobby();
            return;
        }
        room = new Protocol.Room(call.lobby(), local, UUID.randomUUID());
        listener = api.listen();
        if (listener == 0 || api.owner(room.id()) != local ||
                !api.put(room.id(), HOST, Long.toUnsignedString(local)) ||
                !api.put(room.id(), SESSION, room.epoch().toString()) ||
                !api.put(room.id(), KEY, Protocol.TAG)) {
            stop(listener == 0 ? "relay_error" : "lobby_error");
            return;
        }
        LOG.info("Steam host ready, inviteOnly={}, app={}, relay={}, auth={}", privateRoom, status.appId(), status.relay(), status.auth());
        notice = "hosting";
        phase = HOSTING;
    }

    private void resolveLobby() {
        String tag = api.get(pendingLobby, KEY);
        if (tag.isEmpty()) return;
        if (!Protocol.TAG.equals(tag)) { stop("incompatible"); return; }
        long owner = api.owner(pendingLobby);
        String epoch = api.get(pendingLobby, SESSION);
        String host = api.get(pendingLobby, HOST);
        if (owner == 0 || epoch.isEmpty() || host.isEmpty()) return;
        if (owner == local || !api.isFriend(owner) || (expectedHost != 0 && owner != expectedHost) ||
                !Long.toUnsignedString(owner).equals(host) || !api.member(pendingLobby, local)) {
            stop("access");
            return;
        }
        try {
            room = new Protocol.Room(pendingLobby, owner, UUID.fromString(epoch));
        } catch (IllegalArgumentException e) {
            stop("incompatible");
            return;
        }
        pendingLobby = 0;
        int handle = api.connect(owner);
        if (handle == 0) { stop("relay_error"); return; }
        peers.put(handle, new Peer(handle, owner, Stage.DIALING, now() + 25000));
        phase = CONNECTING;
        notice = "connecting";
    }

    private void validateRoom() {
        if (api.owner(room.id()) != room.host() || !api.member(room.id(), local) ||
                !Long.toUnsignedString(room.host()).equals(api.get(room.id(), HOST)) ||
                !room.epoch().toString().equals(api.get(room.id(), SESSION)) ||
                !Protocol.TAG.equals(api.get(room.id(), KEY))) {
            stop("host_left");
            return;
        }
        for (Peer p : List.copyOf(peers.values())) {
            if (p.stage == Stage.OFFER) continue;
            if (!api.member(room.id(), p.remote) || !api.isFriend(p.remote)) {
                finishPeer(p, "host_left");
                if (room == null) return;
                continue;
            }
            changed(p.handle);
            if (room == null) return;
        }
    }

    private void changed(int handle) {
        Steam.Info info = api.info(handle);
        Peer p = peers.get(handle);
        // Ignore unrelated socket callbacks from other SDK users in this process.
        if (p == null && (listener == 0 || info == null || info.listen() != listener)) return;
        if (info == null || info.state() == Steam.CLOSED || info.state() == Steam.FAILED || info.state() <= 0) {
            if (p != null) {
                int code = info == null ? 0 : info.reason();
                String reason = SteamFailure.connection(code, p.stage == Stage.DIALING || p.stage == Stage.OFFER);
                LOG.info("Steam connection ended, phase={}, code={}, reason={}, relay={}, auth={}",
                        p.stage, code, reason, status.relay(), status.auth());
                finishPeer(p, reason);
            } else if (info != null) api.drop(handle, false);
            return;
        }
        if (p == null) {
            if (phase != HOSTING || info.state() != Steam.CONNECTING ||
                    info.remote() == 0 || !status.loggedOn() || peers.size() >= MAX_GUESTS ||
                    !api.isFriend(info.remote()) || blocked.contains(info.remote()) ||
                    (privateRoom && !invited.contains(info.remote())) ||
                    peers.values().stream().anyMatch(other -> other.remote == info.remote())) {
                api.drop(handle, false, SteamFailure.closeCode(peers.size() >= MAX_GUESTS ? "full" : "access"));
                return;
            }
            p = new Peer(handle, info.remote(), Stage.OFFER, now() + 1200);
            peers.put(handle, p);
        }
        if (info.remote() != p.remote || (hosting && info.listen() != listener)) {
            finishPeer(p, "access");
            return;
        }
        if (info.state() != Steam.CONNECTED) return;
        if (!info.secureRelay() || !api.member(room.id(), p.remote) || api.owner(room.id()) != room.host()) {
            finishPeer(p, "access");
            return;
        }
        if (p.stage != Stage.DIALING) return;
        p.stage = hosting ? Stage.WAIT_HELLO : Stage.WAIT_READY;
        p.deadline = now() + (hosting ? 8000 : 20000);
        if (!hosting) {
            p.name = guestName;
            p.pending = Protocol.hello(room, guestName);
        }
    }

    private void service(Peer p, long time) {
        if (p.stage != Stage.STREAM && time >= p.deadline) {
            finishPeer(p, p.stage == Stage.DIALING ? "connect_timeout" : "timeout");
            return;
        }
        if (p.stage == Stage.OFFER) {
            if (!api.member(room.id(), p.remote)) return;
            if (!api.accept(p.handle)) { finishPeer(p, "access"); return; }
            p.stage = Stage.DIALING;
            p.deadline = time + 25000;
            return;
        }
        if (p.stage == Stage.DIALING) return;
        if (p.stage == Stage.ATTACHING && p.attaching.isDone()) finishAttach(p);
        if (peers.get(p.handle) != p) return;
        if (p.stage != Stage.STREAM || p.channel.isOpen()) api.receive(p.handle, bytes -> receive(p, bytes));
        if (peers.get(p.handle) == p) flush(p, time);
    }

    private void finishAttach(Peer p) {
        try {
            p.channel = p.attaching.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof Endpoint.Refused refusal) reject(p, refusal.getMessage());
            else {
                LOG.warn("S2W channel registration failed", e);
                reject(p, "closed");
            }
            return;
        }
        if (!p.permit.valid() || !p.channel.isOpen() || !endpoint.active() ||
                !api.isFriend(p.remote) || !api.member(room.id(), p.remote)) {
            reject(p, "access");
            return;
        }
        if (hosting) p.pending = Protocol.ready(room);
        else { phase = LINKED; notice = "login"; }
        p.stage = Stage.STREAM;
        LOG.info("S2W channel admitted, side={}, peers={}", hosting ? "host" : "guest", peers.size());
        p.channel.startReading();
    }

    private void receive(Peer p, byte[] bytes) {
        if (peers.get(p.handle) != p) return;
        try {
            switch (p.stage) {
                case WAIT_HELLO -> {
                    String proposed = Protocol.readHello(room, bytes);
                    if (peers.values().stream().anyMatch(other -> proposed.equalsIgnoreCase(other.name))) {
                        reject(p, "name");
                    } else {
                        p.name = proposed;
                        attach(p);
                    }
                }
                case WAIT_READY -> {
                    Protocol.Reply reply = Protocol.readReply(room, bytes);
                    if (reply.accepted()) attach(p);
                    else finishPeer(p, safeReason(reply.reason()));
                }
                case STREAM -> p.channel.receive(bytes);
                default -> reject(p, "protocol");
            }
        } catch (IOException invalid) {
            if (p.stage == Stage.STREAM) finishPeer(p, "overload");
            else reject(p, "protocol");
        }
    }

    private void flush(Peer p, long time) {
        // Stop after a fair share. Preserve the very same message on SDK backpressure.
        for (int i = 0; i < 16; i++) {
            if (p.pending == null && p.stage == Stage.STREAM) p.pending = p.channel.pollOutbound();
            if (p.pending == null) {
                if (p.channel != null && !p.channel.isOpen()) finishPeer(p, "disconnected");
                return;
            }
            int result = api.send(p.handle, p.pending);
            if (result == Steam.LIMIT_EXCEEDED) {
                if (p.blockedSince == 0) p.blockedSince = time;
                if (time - p.blockedSince >= 12000) finishPeer(p, "overload");
                return;
            }
            if (result != Steam.OK) {
                LOG.warn("Steam send failed, phase={}, code={}, relay={}, auth={}",
                        p.stage, result, status.relay(), status.auth());
                finishPeer(p, "disconnected");
                return;
            }
            p.blockedSince = 0;
            p.pending = null;
        }
    }

    private void attach(Peer p) {
        if (!endpoint.active() || !api.isFriend(p.remote) || !api.member(room.id(), p.remote)) {
            reject(p, "access"); return;
        }
        p.permit = new Permit(p.remote, p.name);
        p.stage = Stage.ATTACHING;
        p.deadline = now() + 15000;
        p.attaching = endpoint.attach(p.permit);
    }

    private static String safeReason(String code) {
        return REJECTIONS.contains(code) ? code : "access";
    }

    private void reject(Peer p, String reason) {
        if (hosting && p.stage != Stage.STREAM) {
            if ("registry".equals(reason)) notifyUser(reason);
            api.send(p.handle, Protocol.reject(room, safeReason(reason)));
            remove(p, true, reason);
        } else finishPeer(p, reason);
    }

    private void finishPeer(Peer p, String reason) {
        if (peers.get(p.handle) != p) return;
        if (!hosting) stop(reason);
        else remove(p, p.stage == Stage.STREAM && !p.channel.isOpen(), reason);
    }

    private void remove(Peer p, boolean linger, String reason) {
        if (peers.remove(p.handle) != p) return;
        if (p.permit != null) p.permit.revoke(reason);
        if (!NORMAL_END.contains(reason))
            LOG.info("Closing S2W peer, phase={}, reason={}, queuedBytes={}", p.stage, reason,
                    p.channel == null ? 0 : p.channel.queuedBytes());
        if (p.channel != null) cleanup("channel", p.channel::dispose);
        else if (p.attaching != null) p.attaching.thenAccept(S2wChannel::dispose);
        cleanup("connection", () -> api.drop(p.handle, linger, hosting ? SteamFailure.closeCode(reason) : 1000));
    }

    /** One failed SDK call must not strand other channels or keep the integrated world published. */
    private void cleanup(String operation, Runnable task) {
        try {
            task.run();
        } catch (RuntimeException | LinkageError error) {
            shutdown = true;
            LOG.warn("Steam cleanup failed during {}", operation, error);
        }
    }

    public void stop(String reason) {
        var old = endpoint;
        if (old != null) LOG.info("S2W session ended, phase={}, reason={}, relay={}, auth={}",
                phase, reason, status.relay(), status.auth());
        endpoint = null;
        if (room != null && hosting) cleanup("seal lobby", () -> {
            if (api.owner(room.id()) == local) api.seal(room.id());
        });
        for (Peer p : List.copyOf(peers.values())) remove(p, false, reason);
        if (listener != 0) cleanup("listener", () -> api.unlisten(listener));
        long joined = room != null ? room.id() : pendingCall == 0 ? pendingLobby : 0;
        if (joined != 0) cleanup("leave lobby", () -> api.leave(joined));
        room = null;
        hosting = false;
        listener = 0;
        if (pendingCall != 0) {
            cancelledCalls.add(pendingCall);
            if (cancelledCalls.size() > 128) cancelledCalls.removeFirst();
        }
        pendingCall = pendingLobby = expectedHost = 0;
        guestName = null;
        invited.clear();
        blocked.clear();
        phase = IDLE;
        notifyUser(reason);
        if (old != null) cleanup("endpoint", () -> old.closed(reason));
    }
}
