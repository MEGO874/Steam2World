package dev.mego.s2w.steam;

import java.util.List;
import java.util.function.Consumer;

/** All methods run on one Steam thread. Identifiers are unsigned 64-bit values, never nicknames. */
public interface Steam extends AutoCloseable {
    int CONNECTING = 1, CONNECTED = 3, CLOSED = 4, FAILED = 5;
    int CREATE = 513, JOIN = 504;
    int OK = 1, LIMIT_EXCEEDED = 25;
    int PRIVATE = 0, FRIENDS = 1;
    record Friend(long id, String name, long lobby) {}
    record Status(long user, int appId, boolean loggedOn, int relay, int auth) {}
    record Info(long remote, int listen, int state, int flags, int reason) {
        public boolean secureRelay() {
            return remote != 0 && (flags & 3) == 0 && (flags & 16) != 0;
        }
    }
    sealed interface Event permits Call, Invite, Changed, Shutdown {}
    record Call(long ticket, int kind, long lobby, int result) implements Event {}
    record Invite(long lobby, long friend) implements Event {}
    record Changed(int handle) implements Event {}
    record Shutdown() implements Event {}

    Status status();
    void pump(Consumer<Event> events);
    List<Friend> friends();
    String name(long user);
    boolean isFriend(long user);
    long create(int privacy, int maxPlayers);
    long join(long lobby);
    void leave(long lobby);
    boolean invite(long lobby, long friend);
    boolean put(long lobby, String key, String value);
    String get(long lobby, String key);
    void requestData(long lobby);
    long owner(long lobby);
    boolean member(long lobby, long user);
    void seal(long lobby);
    int listen();
    void unlisten(int handle);
    int connect(long host);
    boolean accept(int handle);
    Info info(int handle);
    int send(int handle, byte[] data);
    void receive(int handle, Consumer<byte[]> messages);
    default void drop(int handle, boolean linger) { drop(handle, linger, 1000); }
    void drop(int handle, boolean linger, int reason);
    @Override void close();
}
