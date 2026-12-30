package dev.mego.s2w.session;

import dev.mego.s2w.steam.Steam;
import java.util.List;

/** Immutable snapshot read by the client thread. */
public record SessionView(Phase phase, String notice, long lobby, int relay, int auth, int appId, boolean inviteOnly,
                          List<Steam.Friend> friends, List<Guest> guests, Invitation invitation) {
    public enum Phase { OFF, STARTING, IDLE, OPENING, HOSTING, JOINING, CONNECTING, LINKED, ERROR }
    public record Guest(long id, String name) {}
    public record Invitation(long lobby, long friend, String name) {}
    public boolean hosting() { return phase == Phase.HOSTING; }
    public static SessionView basic(Phase phase, String notice) {
        return new SessionView(phase, notice, 0, 0, 0, 0, true, List.of(), List.of(), null);
    }
}
