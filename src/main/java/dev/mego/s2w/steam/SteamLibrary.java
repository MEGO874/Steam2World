package dev.mego.s2w.steam;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Platform;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/** Only the private test artifact contains Valve's Win64 redistributable. */
public final class SteamLibrary {
    static final int TEST_APP = 480;
    static final String DLL_HASH = "e6d9bafb9a41e42fba7b21553db49f8719027af3f0deb23ff86cfc44d60e776d";
    static final String LOCAL_LIBRARY = "config/s2w/steam_api64.dll";
    private static final String RESOURCE = "/s2w-native/win64/steam_api64.dll";
    private static final int MAX_LIBRARY_BYTES = 1024 * 1024;

    static final class Problem extends IOException {
        final String key;
        Problem(String key, String detail) {
            super(detail);
            this.key = key;
        }
    }

    @FunctionalInterface
    interface Hint extends AutoCloseable {
        @Override void close() throws IOException;
    }

    private SteamLibrary() {}

    static boolean testing() {
        return SteamLibrary.class.getResource(RESOURCE) != null || Boolean.getBoolean("s2w.spacewar");
    }

    static void validate(byte[] data) throws IOException {
        try {
            var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
            if (!DLL_HASH.equals(hash)) throw new Problem("dll", "Unexpected Steamworks 1.65 steam_api64.dll checksum");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static byte[] read(InputStream stream) throws IOException {
        byte[] bytes = stream.readNBytes(MAX_LIBRARY_BYTES + 1);
        validate(bytes);
        return bytes;
    }

    private static Path locate(Path gameDir) throws IOException {
        String explicit = System.getProperty("s2w.steamApi");
        if (explicit != null) return Path.of(explicit);
        try (InputStream stream = SteamLibrary.class.getResourceAsStream(RESOURCE)) {
            if (stream == null) return gameDir.resolve(LOCAL_LIBRARY);
            Path dir = gameDir.resolve(".s2w").resolve(DLL_HASH.substring(0, 16));
            Files.createDirectories(dir);
            Path dll = dir.resolve("steam_api64.dll");
            if (Files.notExists(dll, LinkOption.NOFOLLOW_LINKS)) {
                byte[] data = read(stream);
                Path tmp = Files.createTempFile(dir, "steam_api64-", ".part");
                try {
                    Files.write(tmp, data);
                    Files.move(tmp, dll);
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
            return dll;
        }
    }

    static SteamApi load(Path gameDir) throws IOException {
        if (!Platform.isWindows() || Native.POINTER_SIZE != 8 || !Platform.isIntel())
            throw new Problem("platform", "Windows x64 required");
        Path dll;
        try {
            dll = locate(gameDir);
            if (!Files.isRegularFile(dll, LinkOption.NOFOLLOW_LINKS))
                throw new Problem("dll", "Expected Steamworks 1.65 under " + LOCAL_LIBRARY);
            try (var input = Files.newInputStream(dll, LinkOption.NOFOLLOW_LINKS)) {
                read(input);
            }
        } catch (Problem known) {
            throw known;
        } catch (IOException | InvalidPathException e) {
            var problem = new Problem("dll", "Cannot read Steamworks 1.65 library");
            problem.initCause(e);
            throw problem;
        }
        return Native.load(dll.toAbsolutePath().toString(), SteamApi.class,
                Map.of(Library.OPTION_STRING_ENCODING, StandardCharsets.UTF_8.name()));
    }

    static int expectedApp() throws IOException {
        if (testing()) return TEST_APP;
        int id = Integer.getInteger("s2w.appId", 0);
        if (id <= 0 || id == TEST_APP)
            throw new Problem("app_setup", "Configure an approved s2w.appId, or explicitly opt into the Spacewar test");
        return id;
    }

    /** Steam reads its development hint from the working directory. Never replace someone else's file. */
    static Hint hint(Path workingDir, boolean test) throws IOException {
        if (!test) return () -> {};
        Path hint = workingDir.resolve("steam_appid.txt");
        String id = Integer.toString(TEST_APP);
        try {
            Files.writeString(hint, id, StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW);
        } catch (FileAlreadyExistsException exists) {
            if (!Files.isRegularFile(hint, LinkOption.NOFOLLOW_LINKS) || Files.size(hint) > 32 ||
                    !id.equals(Files.readString(hint, StandardCharsets.US_ASCII).strip()))
                throw new Problem("appid", "Conflicting steam_appid.txt");
            return () -> {};
        }
        var created = Files.readAttributes(hint, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return () -> {
            if (Files.notExists(hint, LinkOption.NOFOLLOW_LINKS)) return;
            var current = Files.readAttributes(hint, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (current.isRegularFile() && created.creationTime().equals(current.creationTime()) &&
                    java.util.Objects.equals(current.fileKey(), created.fileKey()) && current.size() == id.length()
                    && id.equals(Files.readString(hint, StandardCharsets.US_ASCII))) Files.deleteIfExists(hint);
        };
    }
}
