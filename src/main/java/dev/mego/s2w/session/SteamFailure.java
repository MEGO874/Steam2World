package dev.mego.s2w.session;

/** Map public Steam SDK error codes to fixed translation keys, never peer-supplied log strings. */
public final class SteamFailure {
    private SteamFailure() {}

    // Reserve the wire values across releases. Closing a host is reported as host_left to a guest.
    private enum Close {
        HOST_LEFT(1101), KICKED(1102), ACCESS(1103), FULL(1104), NAME(1105), PROFILE(1106),
        REGISTRY(1107), PROTOCOL(1108), OVERLOAD(1109);

        final int code;
        final String key = name().toLowerCase(java.util.Locale.ROOT);
        Close(int code) { this.code = code; }
    }

    public static String lobby(int code, boolean creating) {
        if (creating) return switch (code) {
            case 3, 20, 21 -> "steam_offline";
            case 15 -> "steam_rights";
            case 16 -> "timeout";
            case 25, 84 -> "rate_limit";
            default -> "lobby_error";
        };
        return switch (code) {
            case 2 -> "host_left";
            case 3, 6, 9, 10, 11 -> "access";
            case 4 -> "full";
            case 7 -> "steam_rights";
            case 15 -> "rate_limit";
            default -> "lobby_error";
        };
    }

    // Steam reserves 1000..1999 for application-defined close reasons.
    public static int closeCode(String reason) {
        if (reason.equals("closed")) return Close.HOST_LEFT.code;
        for (Close close : Close.values()) if (close.key.equals(reason)) return close.code;
        return 1000;
    }

    public static String connection(int code, boolean dialing) {
        for (Close close : Close.values()) if (close.code == code) return close.key;
        return switch (code) {
            case 3001, 5005 -> "steam_offline";
            case 3002, 3003, 3004, 5006 -> "relay_error";
            case 3005 -> "steam_rights";
            case 4001, 5003 -> dialing ? "connect_timeout" : "link_timeout";
            case 4002, 4003 -> "identity_error";
            case 4006 -> "incompatible";
            case 5008, 5010 -> "host_left";
            case 5009 -> "network_blocked";
            default -> dialing ? "relay_error" : "disconnected";
        };
    }
}
