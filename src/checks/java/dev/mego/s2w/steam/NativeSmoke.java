package dev.mego.s2w.steam;

import com.sun.jna.Memory;
import com.sun.jna.NativeLibrary;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/** Explicit, local Spacewar test. Never invites friends. */
public final class NativeSmoke {
    /** Steam routes a call to the same user locally. This exercises the callbacks, not the relay. */
    private static void testDial(NativeSteam steam, int listen) throws Exception {
        long me = steam.status().user();
        int client = steam.connect(me);
        if (client == 0) throw new AssertionError("Self dial not supported");
        int[] server = {0};
        Set<Integer> connected = new HashSet<>();
        try {
            long end = System.nanoTime() + 12_000_000_000L;
            while (System.nanoTime() < end && connected.size() < 2) {
                steam.pump(event -> {
                    if (!(event instanceof Steam.Changed changed)) return;
                    int handle = changed.handle();
                    var info = steam.info(handle);
                    if (info == null || info.remote() != me) return;
                    System.out.println("Loopback peer state=" + info.state() + " flags=" + info.flags() + " end=" + info.reason());
                    if (handle != client && info.listen() == listen && info.state() == Steam.CONNECTING) {
                        server[0] = handle;
                        if (!steam.accept(handle)) throw new AssertionError("AcceptConnection");
                    }
                    if (info.state() == Steam.CONNECTED) connected.add(handle);
                });
                Thread.sleep(5);
            }
            if (!connected.contains(client) || !connected.contains(server[0])) throw new AssertionError("P2P callback timeout");
            byte[] payload = {1, 2, 3, 4};
            if (steam.send(client, payload) != Steam.OK) throw new AssertionError("P2P send");
            var received = new AtomicReference<byte[]>();
            while (System.nanoTime() < end && received.get() == null) {
                steam.pump(event -> {});
                steam.receive(server[0], received::set);
                Thread.sleep(5);
            }
            if (!Arrays.equals(payload, received.get())) throw new AssertionError("P2P data");
            System.out.println("PASS ConnectP2P to self, status callbacks, AcceptConnection and delivery");
        } finally {
            if (server[0] != 0) steam.drop(server[0], false);
            steam.drop(client, false);
        }
    }

    public static void main(String[] args) throws Exception {
        Path here = Path.of("").toAbsolutePath();
        if (!SteamLibrary.testing()) throw new IllegalStateException("Spacewar mode required");
        SteamApi api = SteamLibrary.load(here);
        Path embedded = here.resolve(".s2w").resolve(SteamLibrary.DLL_HASH.substring(0, 16)).resolve("steam_api64.dll");
        boolean publicJar = Boolean.getBoolean("s2w.qaPublic");
        Path library = publicJar ? here.resolve(SteamLibrary.LOCAL_LIBRARY) : embedded;
        String explicit = System.getProperty("s2w.steamApi");
        if (explicit == null) {
            if (!NativeSteam.class.getResource("NativeSteam.class").getProtocol().equals("jar"))
                throw new AssertionError("Packaged test requires the mod jar");
            SteamLibrary.validate(java.nio.file.Files.readAllBytes(library));
            if (publicJar && SteamLibrary.class.getResource("/s2w-native/win64/steam_api64.dll") != null)
                throw new AssertionError("Unexpected native in public release");
            System.out.println(publicJar ? "PASS public jar loaded the configured DLL" :
                    "PASS mod jar extracted the verified library");
        }
        NativeLibrary dll = NativeLibrary.getInstance(explicit == null ? library.toString() : explicit);
        for (var method : SteamApi.class.getDeclaredMethods()) dll.getFunction(method.getName());
        try (Memory id = new Memory(136)) {
            id.clear();
            long example = 0x0110000100000042L;
            api.SteamAPI_SteamNetworkingIdentity_SetSteamID64(id, example);
            if (id.getInt(0) != 16 || id.getInt(4) != 8 || id.getLong(8) != example ||
                    api.SteamAPI_SteamNetworkingIdentity_GetSteamID64(id) != example) throw new AssertionError("Steam ABI");
        }
        System.out.println("PASS Steamworks DLL checksum, " + SteamApi.class.getDeclaredMethods().length + " exports and SteamID ABI");
        if (args.length > 0 && args[0].equals("abi")) return;
        try (var steam = NativeSteam.open(here)) {
            var status = steam.status();
            if (status.appId() != 480 || !status.loggedOn()) throw new AssertionError("Not online in Spacewar");
            System.out.println("PASS Steam AppID " + status.appId() + ", online");
            try (var event = new Memory(24)) {
                var invite = new Steam.Invite(2222, 1111);
                event.setLong(0, invite.friend());
                event.setLong(8, invite.lobby());
                event.setLong(16, status.appId());
                if (!invite.equals(steam.decodeEvent(503, event, 24))) throw new AssertionError("LobbyInvite_t");
                if (steam.decodeEvent(503, event, 16) != null) throw new AssertionError("Short callback");
                event.setLong(16, 481);
                if (steam.decodeEvent(503, event, 24) != null) throw new AssertionError("Wrong app invite");
                event.setLong(0, invite.lobby());
                event.setLong(8, invite.friend());
                if (!invite.equals(steam.decodeEvent(333, event, 16))) throw new AssertionError("GameLobbyJoinRequested_t");
                System.out.println("PASS simulated invite callback layouts and AppID isolation");
            }
            int[] pair;
            try (var a = new Memory(4); var b = new Memory(4)) {
                var socketPair = dll.getFunction("SteamAPI_ISteamNetworkingSockets_CreateSocketPair");
                var sockets = api.SteamAPI_SteamNetworkingSockets_SteamAPI_v013();
                if ((byte) socketPair.invoke(byte.class, new Object[] {sockets, a, b, (byte) 0, null, null}) == 0)
                    throw new AssertionError("CreateSocketPair failed");
                pair = new int[]{a.getInt(0), b.getInt(0)};
            }
            try {
                var bytes = new byte[16384];
                new Random(264).nextBytes(bytes);
                for (int i = 0; i < 2; i++) {
                    if (steam.send(pair[i], bytes) != Steam.OK) throw new AssertionError("Send");
                    var got = new AtomicReference<byte[]>();
                    long end = System.nanoTime() + 5_000_000_000L;
                    while (got.get() == null && System.nanoTime() < end) {
                        steam.pump(e -> {});
                        steam.receive(pair[1-i], got::set);
                        Thread.sleep(5);
                    }
                    if (!Arrays.equals(bytes, got.get())) throw new AssertionError("Receive");
                }
                System.out.println("PASS Steam CreateSocketPair 16 KiB bidirectional");
            } finally {
                for (int handle : pair) steam.drop(handle, false);
            }
            long ticket = steam.create(Steam.PRIVATE, 2);
            var created = new AtomicReference<Steam.Call>();
            int listen = 0;
            try {
                long end = System.nanoTime() + 25_000_000_000L;
                while (System.nanoTime() < end) {
                    steam.pump(e -> {
                        if (e instanceof Steam.Call c && c.ticket() == ticket) created.set(c);
                    });
                    status = steam.status();
                    if (created.get() != null && status.relay() == 100 && status.auth() == 100) break;
                    Thread.sleep(25);
                }
                Steam.Call call = created.get();
                if (call == null || call.result() != Steam.OK) throw new AssertionError("Lobby result " + (call == null ? "timeout" : call.result()));
                long id = call.lobby();
                if (!steam.member(id, status.user()) || steam.owner(id) != status.user() ||
                        !steam.put(id, "s2w-test", "1") || !"1".equals(steam.get(id, "s2w-test"))) throw new AssertionError("Lobby metadata");
                System.out.println("PASS private lobby, member, ownership and metadata");
                // Re-enter only the private lobby this exact process created. Never target a third party.
                long reenter = steam.join(id);
                var entered = new AtomicReference<Steam.Call>();
                long limit = System.nanoTime() + 10_000_000_000L;
                while (entered.get() == null && System.nanoTime() < limit) {
                    steam.pump(event -> {
                        if (event instanceof Steam.Call c && c.ticket() == reenter && c.kind() == Steam.JOIN)
                            entered.set(c);
                    });
                    Thread.sleep(20);
                }
                if (entered.get() == null || entered.get().lobby() != id || entered.get().result() != Steam.OK)
                    throw new AssertionError("Steam LobbyEnter result " + (entered.get() == null ? "timeout" : entered.get().result()));
                System.out.println("PASS JoinLobby of own private lobby and LobbyEnter_t");
                listen = steam.listen();
                System.out.println("Steam relay=" + status.relay() + " auth=" + status.auth() + " listening=" + (listen != 0));
                if (listen == 0 || status.relay() != 100 || status.auth() != 100) throw new AssertionError("SDR not ready");
                if (Arrays.asList(args).contains("dial")) testDial(steam, listen);
            } finally {
                if (listen != 0) steam.unlisten(listen);
                if (created.get() != null && created.get().lobby() != 0) steam.leave(created.get().lobby());
            }
        }
    }
}
