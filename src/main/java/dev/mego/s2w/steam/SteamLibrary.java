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

/** The release carries the Win64 redistributable. Only the Steam menu needs native code. */
public final class SteamLibrary {
    static final int SPACEWAR = 480;
    static final String DLL_HASH = "e6d9bafb9a41e42fba7b21553db49f8719027af3f0deb23ff86cfc44d60e776d";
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

    private static Path cacheDirectory(Path parent, String name) throws IOException {
        Path dir = parent.resolve(name);
        try {
            Files.createDirectory(dir);
        } catch (FileAlreadyExistsException exists) {
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))
                throw new Problem("dll", "Invalid Steam2World cache directory: " + name);
        }
        return dir;
    }

    private static boolean verified(Path dll) throws IOException {
        if (Files.notExists(dll, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!Files.isRegularFile(dll, LinkOption.NOFOLLOW_LINKS))
            throw new Problem("dll", "Expected a regular file in the Steam2World cache");
        try (var input = Files.newInputStream(dll, LinkOption.NOFOLLOW_LINKS)) {
            read(input);
            return true;
        } catch (Problem wrongHash) {
            return false;
        }
    }

    static Path libraryPath(Path gameDir) throws IOException {
        Path cache = cacheDirectory(gameDir.toAbsolutePath(), ".s2w");
        Path dir = cacheDirectory(cache, DLL_HASH.substring(0, 16));
        Path dll = dir.resolve("steam_api64.dll");
        if (verified(dll)) return dll;

        byte[] data;
        try (InputStream input = SteamLibrary.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new Problem("dll", "Steamworks resource missing from the mod JAR");
            data = read(input);
        }
        // Publish only complete files. Another game instance may have populated the same cache.
        Path tmp = Files.createTempFile(dir, "steam_api64-", ".part");
        try {
            Files.write(tmp, data);
            try {
                Files.move(tmp, dll, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(tmp, dll, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException failed) {
            if (!verified(dll)) throw failed;
        } finally {
            Files.deleteIfExists(tmp);
        }
        if (!verified(dll)) throw new Problem("dll", "Steamworks cache verification failed");
        return dll;
    }

    static SteamApi load(Path gameDir) throws IOException {
        if (!Platform.isWindows() || Native.POINTER_SIZE != 8 || !Platform.isIntel())
            throw new Problem("platform", "Windows x64 required");
        Path dll;
        try {
            dll = libraryPath(gameDir);
        } catch (Problem known) {
            throw known;
        } catch (IOException | InvalidPathException e) {
            var problem = new Problem("dll", "Cannot prepare the Steam2World native cache: " + e.getClass().getSimpleName());
            problem.initCause(e);
            throw problem;
        }
        return Native.load(dll.toAbsolutePath().toString(), SteamApi.class,
                Map.of(Library.OPTION_STRING_ENCODING, StandardCharsets.UTF_8.name()));
    }

    static int expectedApp() throws Problem {
        String override = System.getProperty("s2w.appId");
        if (override == null) return SPACEWAR;
        try {
            int id = Integer.parseInt(override);
            if (id > 0) return id;
        } catch (NumberFormatException ignored) {
            // Fail closed when an explicit developer override is malformed.
        }
        throw new Problem("app_setup", "Invalid s2w.appId");
    }

    /** Steam reads its development hint from the working directory. Never replace someone else's file. */
    static Hint hint(Path workingDir, int app) throws IOException {
        if (app != SPACEWAR) return () -> {};
        Path hint = workingDir.resolve("steam_appid.txt");
        String id = Integer.toString(app);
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
