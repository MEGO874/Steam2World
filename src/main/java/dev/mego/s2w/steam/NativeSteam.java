package dev.mego.s2w.steam;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import dev.mego.s2w.transport.ByteQueue;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/** One polling thread owns the SDK, including manual callback dispatch and message lifetimes. */
public final class NativeSteam implements Steam {
    private static final int FRIENDS_ONLY = 4;
    private static final int RELIABLE = 8;
    private static final int PORT = 0;
    private static final int BATCH = 16;
    // Keep the reliable byte stream at 16 KiB per message. Only cap the UDP packet size.
    static final int UDP_PAYLOAD = 1150;
    private static final int OPTIONS = 5;
    private final SteamApi api;
    private final int pipe, app;
    private final Pointer user, utils, friends, mm, sockets, net;
    private final Memory callback = new Memory(24);
    private final Memory result = new Memory(64);
    private final Memory failed = new Memory(1);
    private final Memory game = new Memory(24);
    private final Memory address = new Memory(136);
    private final Memory config = new Memory(OPTIONS * 16L);
    private final Memory connection = new Memory(1024);
    private final Memory outgoing = new Memory(ByteQueue.SLICE);
    private final Memory incoming = new Memory(BATCH * 8L);
    private boolean closed;

    public static NativeSteam open(Path gameDir) throws IOException {
        int app = SteamLibrary.expectedApp();
        SteamApi api = SteamLibrary.load(gameDir);
        if (api.SteamAPI_IsSteamRunning() == 0)
            throw new SteamLibrary.Problem("steam_offline", "Steam is not running");
        boolean initialized = false;
        try {
            try (var error = new Memory(1024);
                 var hint = SteamLibrary.hint(Path.of("").toAbsolutePath(), SteamLibrary.testing())) {
                error.clear();
                int init = api.SteamAPI_InitFlat(error);
                if (init != 0) throw new SteamLibrary.Problem(init == 2 ? "steam_offline" : "steam_error",
                        "SteamAPI_InitFlat " + init + ": " + error.getString(0, "UTF-8"));
                initialized = true;
            }
            return new NativeSteam(api, app);
        } catch (Throwable e) {
            if (initialized) api.SteamAPI_Shutdown();
            throw e;
        }
    }

    private NativeSteam(SteamApi api, int app) throws IOException {
        this.api = api;
        this.app = app;
        pipe = api.SteamAPI_GetHSteamPipe();
        user = api.SteamAPI_SteamUser_v023();
        utils = api.SteamAPI_SteamUtils_v011();
        friends = api.SteamAPI_SteamFriends_v018();
        mm = api.SteamAPI_SteamMatchmaking_v009();
        sockets = api.SteamAPI_SteamNetworkingSockets_SteamAPI_v013();
        net = api.SteamAPI_SteamNetworkingUtils_SteamAPI_v004();
        if (pipe == 0 || user == null || utils == null || friends == null || mm == null || sockets == null || net == null)
            throw new IOException("Steamworks interfaces unavailable");
        if (api.SteamAPI_ISteamUtils_GetAppID(utils) != app) throw new SteamLibrary.Problem("app_setup", "Unexpected Steam AppID");
        if (api.SteamAPI_ISteamUser_BLoggedOn(user) == 0) throw new SteamLibrary.Problem("steam_offline", "Steam is offline");
        api.SteamAPI_ManualDispatch_Init();
        config.clear();
        option(0, 104, 0); // No ICE / IP exchange. Use Steam Datagram Relay.
        option(1, 9, 2 * 1024 * 1024); // SendBufferSize
        option(2, 47, 2 * 1024 * 1024); // RecvBufferSize
        option(3, 49, ByteQueue.SLICE); // RecvMaxMessageSize
        option(4, 32, UDP_PAYLOAD); // MTU_PacketSize, leave room for tunnels on small paths
        api.SteamAPI_ISteamNetworkingSockets_InitAuthentication(sockets);
        api.SteamAPI_ISteamNetworkingUtils_InitRelayNetworkAccess(net);
    }

    private void option(int index, int key, int value) {
        long start = index * 16L;
        config.setInt(start, key);
        config.setInt(start + 4, 1); // Int32
        config.setInt(start + 8, value);
    }

    @Override public Status status() {
        return new Status(api.SteamAPI_ISteamUser_GetSteamID(user), app, api.SteamAPI_ISteamUser_BLoggedOn(user) != 0,
                api.SteamAPI_ISteamNetworkingUtils_GetRelayNetworkStatus(net, null),
                api.SteamAPI_ISteamNetworkingSockets_GetAuthenticationStatus(sockets, null));
    }

    @Override public void pump(Consumer<Event> events) {
        api.SteamAPI_ManualDispatch_RunFrame(pipe);
        for (int count = 0; count < 256 && api.SteamAPI_ManualDispatch_GetNextCallback(pipe, callback) != 0; count++) {
            Event event;
            try {
                event = decodeEvent(callback.getInt(4), callback.getPointer(8), callback.getInt(16));
            } finally {
                api.SteamAPI_ManualDispatch_FreeLastCallback(pipe);
            }
            if (event != null) events.accept(event);
        }
    }

    Event decodeEvent(int id, Pointer data, int bytes) {
        if (id == 704) return new Shutdown();
        if (data == null) return null;
        if (id == 1221 && bytes >= 4) return new Changed(data.getInt(0));
        // GameLobbyJoinRequested_t (Steam UI) and LobbyInvite_t (in-game, no overlay required).
        if (id == 333 && bytes >= 16) return new Invite(data.getLong(0), data.getLong(8));
        if (id == 503 && bytes >= 24 && (data.getLong(16) & 0xffffffL) == app)
            return new Invite(data.getLong(8), data.getLong(0));
        if (id != 703 || bytes < 16) return null; // SteamAPICallCompleted_t
        long ticket = data.getLong(0);
        int kind = data.getInt(8), size = data.getInt(12);
        if (kind != CREATE && kind != JOIN) return null;
        failed.clear();
        if (size < (kind == CREATE ? 16 : 20) || size > result.size() ||
                api.SteamAPI_ManualDispatch_GetAPICallResult(pipe, ticket, result, size, kind, failed) == 0 ||
                failed.getByte(0) != 0) return new Call(ticket, kind, 0, -1);
        return kind == CREATE ? new Call(ticket, kind, result.getLong(8), result.getInt(0))
                : new Call(ticket, kind, result.getLong(0), result.getInt(16));
    }

    @Override public List<Friend> friends() {
        int count = api.SteamAPI_ISteamFriends_GetFriendCount(friends, FRIENDS_ONLY);
        var list = new ArrayList<Friend>();
        for (int i = 0; i < count; i++) {
            long id = api.SteamAPI_ISteamFriends_GetFriendByIndex(friends, i, FRIENDS_ONLY);
            boolean online = api.SteamAPI_ISteamFriends_GetFriendPersonaState(friends, id) != 0;
            long lobby = 0;
            if (api.SteamAPI_ISteamFriends_GetFriendGamePlayed(friends, id, game) != 0 &&
                    (game.getLong(0) & 0xFFFFFFL) == app) lobby = game.getLong(16);
            if (id != 0 && (online || lobby != 0)) list.add(new Friend(id, name(id), lobby));
        }
        list.sort(Comparator.comparing((Friend f) -> f.lobby() == 0).thenComparing(Friend::name, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(list);
    }

    @Override public String name(long id) {
        String name = api.SteamAPI_ISteamFriends_GetFriendPersonaName(friends, id);
        if (name == null) return "Steam";
        String plain = name.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\\u00a7]", "").strip();
        return plain.isEmpty() ? "Steam" : plain;
    }
    @Override public boolean isFriend(long id) { return api.SteamAPI_ISteamFriends_GetFriendRelationship(friends, id) == 3; }
    @Override public long create(int privacy, int limit) { return api.SteamAPI_ISteamMatchmaking_CreateLobby(mm, privacy, limit); }
    @Override public long join(long lobby) { return api.SteamAPI_ISteamMatchmaking_JoinLobby(mm, lobby); }
    @Override public void leave(long lobby) { api.SteamAPI_ISteamMatchmaking_LeaveLobby(mm, lobby); }
    @Override public boolean invite(long lobby, long id) { return api.SteamAPI_ISteamMatchmaking_InviteUserToLobby(mm, lobby, id) != 0; }
    @Override public boolean put(long lobby, String key, String value) {
        return api.SteamAPI_ISteamMatchmaking_SetLobbyData(mm, lobby, key, value) != 0;
    }
    @Override public String get(long lobby, String key) {
        return Objects.requireNonNullElse(api.SteamAPI_ISteamMatchmaking_GetLobbyData(mm, lobby, key), "");
    }
    @Override public void requestData(long lobby) {
        api.SteamAPI_ISteamMatchmaking_RequestLobbyData(mm, lobby);
    }
    @Override public long owner(long lobby) { return api.SteamAPI_ISteamMatchmaking_GetLobbyOwner(mm, lobby); }
    @Override public boolean member(long lobby, long id) {
        int n = api.SteamAPI_ISteamMatchmaking_GetNumLobbyMembers(mm, lobby);
        for (int i = 0; i < n; i++) if (api.SteamAPI_ISteamMatchmaking_GetLobbyMemberByIndex(mm, lobby, i) == id) return true;
        return false;
    }
    @Override public void seal(long lobby) { api.SteamAPI_ISteamMatchmaking_SetLobbyJoinable(mm, lobby, (byte) 0); }

    @Override public int listen() {
        return api.SteamAPI_ISteamNetworkingSockets_CreateListenSocketP2P(sockets, PORT, OPTIONS, config);
    }
    @Override public void unlisten(int handle) { api.SteamAPI_ISteamNetworkingSockets_CloseListenSocket(sockets, handle); }
    @Override public int connect(long host) {
        address.clear();
        api.SteamAPI_SteamNetworkingIdentity_SetSteamID64(address, host);
        return api.SteamAPI_ISteamNetworkingSockets_ConnectP2P(sockets, address, PORT, OPTIONS, config);
    }
    @Override public boolean accept(int handle) {
        return api.SteamAPI_ISteamNetworkingSockets_AcceptConnection(sockets, handle) == OK;
    }
    @Override public Info info(int handle) {
        if (api.SteamAPI_ISteamNetworkingSockets_GetConnectionInfo(sockets, handle, connection) == 0) return null;
        // SteamNetConnectionInfo_t starts with SteamNetworkingIdentity (136 bytes), followed by int64 user data.
        return new Info(api.SteamAPI_SteamNetworkingIdentity_GetSteamID64(connection),
                connection.getInt(144), connection.getInt(176), connection.getInt(440), connection.getInt(180));
    }

    @Override public int send(int handle, byte[] bytes) {
        if (bytes.length == 0 || bytes.length > ByteQueue.SLICE) throw new IllegalArgumentException("Bad Steam message length");
        outgoing.write(0, bytes, 0, bytes.length);
        return api.SteamAPI_ISteamNetworkingSockets_SendMessageToConnection(sockets, handle, outgoing, bytes.length, RELIABLE, null);
    }

    @Override public void receive(int handle, Consumer<byte[]> messages) {
        int count = api.SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnConnection(sockets, handle, incoming, BATCH);
        if (count < 0 || count > BATCH) throw new IllegalStateException("Steam receive failed");
        try {
            for (int i = 0; i < count; i++) {
                Pointer message = incoming.getPointer(8L * i);
                int length = message.getInt(8);
                if (length <= 0 || length > ByteQueue.SLICE || message.getInt(12) != handle ||
                        (message.getInt(196) & RELIABLE) == 0) throw new IllegalArgumentException("Invalid Steam message");
                messages.accept(message.getPointer(0).getByteArray(0, length));
            }
        } finally {
            for (int i = 0; i < count; i++) api.SteamAPI_SteamNetworkingMessage_t_Release(incoming.getPointer(8L * i));
        }
    }

    @Override public void drop(int handle, boolean linger, int reason) {
        api.SteamAPI_ISteamNetworkingSockets_CloseConnection(sockets, handle, reason, "S2W closed", (byte) (linger ? 1 : 0));
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        try {
            api.SteamAPI_Shutdown();
        } finally {
            for (var memory : List.of(callback, result, failed, game, address, config, connection, outgoing, incoming))
                memory.close();
        }
    }
}
