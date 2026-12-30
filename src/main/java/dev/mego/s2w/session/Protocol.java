package dev.mego.s2w.session;

import java.io.*;
import java.util.UUID;
import java.util.regex.Pattern;

/** One reliable Steam message per control frame. After READY only vanilla stream bytes are valid. */
public final class Protocol {
    private Protocol() {}
    public static final String MINECRAFT = "26.4";
    public static final int GAME_PROTOCOL = 778;
    public static final int VERSION = 1;
    public static final String TAG = "s2w/" + VERSION + "/" + MINECRAFT + "/local";
    private static final int MAGIC = 0x53325731;
    private static final int HELLO = 1, READY = 2, REJECT = 3;
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{1,16}");

    public record Room(long id, long host, UUID epoch) {}
    public record Reply(boolean accepted, String reason) {}

    public static boolean validName(String name) {
        return name != null && USERNAME.matcher(name).matches();
    }

    public static byte[] hello(Room room, String name) {
        if (!validName(name)) throw new IllegalArgumentException("Invalid local profile name");
        return frame(HELLO, room, name);
    }

    public static byte[] ready(Room room) { return frame(READY, room, ""); }
    public static byte[] reject(Room room, String code) { return frame(REJECT, room, code); }

    private static byte[] frame(int type, Room room, String value) {
        try {
            var bytes = new ByteArrayOutputStream();
            var out = new DataOutputStream(bytes);
            out.writeInt(MAGIC);
            out.writeByte(type);
            out.writeShort(VERSION);
            out.writeInt(GAME_PROTOCOL);
            out.writeLong(room.id());
            out.writeLong(room.host());
            out.writeLong(room.epoch().getMostSignificantBits());
            out.writeLong(room.epoch().getLeastSignificantBits());
            out.writeUTF(value);
            if (bytes.size() > 1024) throw new IllegalArgumentException("Frame too large");
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private record Frame(int type, String text) {}

    private static Frame decode(Room room, byte[] data) throws IOException {
        if (data.length > 1024) throw new IOException("Oversized S2W frame");
        var in = new DataInputStream(new ByteArrayInputStream(data));
        if (in.readInt() != MAGIC) throw new IOException("Wrong magic");
        int type = in.readUnsignedByte();
        if (in.readUnsignedShort() != VERSION || in.readInt() != GAME_PROTOCOL ||
                in.readLong() != room.id() || in.readLong() != room.host() ||
                !new UUID(in.readLong(), in.readLong()).equals(room.epoch())) {
            throw new IOException("Wrong session or protocol");
        }
        String value = in.readUTF();
        if (in.available() != 0) throw new IOException("Trailing bytes");
        return new Frame(type, value);
    }

    public static String readHello(Room room, byte[] data) throws IOException {
        Frame frame = decode(room, data);
        if (frame.type != HELLO || !validName(frame.text)) throw new IOException("Expected HELLO");
        return frame.text;
    }

    public static Reply readReply(Room room, byte[] data) throws IOException {
        Frame frame = decode(room, data);
        if (frame.type == READY && frame.text.isEmpty()) return new Reply(true, "");
        if (frame.type == REJECT && frame.text.matches("[a-z_]{1,32}")) return new Reply(false, frame.text);
        throw new IOException("Expected READY or REJECT");
    }
}
