package dev.mego.s2w.steam;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Check the packaged bytes and AppID lifecycle without executing native code. */
public final class LibraryChecks {
    private static int initCounter;

    private static int initialize(Path root, java.util.function.IntSupplier task) throws IOException {
        try (var hint = SteamLibrary.hint(root, SteamLibrary.expectedApp())) {
            return task.getAsInt();
        }
    }

    public static void run(Path root) throws IOException {
        if (System.getProperty("s2w.appId") != null || SteamLibrary.expectedApp() != 480)
            throw new AssertionError("Default AppID is not 480");
        Path hint = root.resolve("steam_appid.txt");
        int result = initialize(root, () -> {
            try {
                if (!"480".equals(Files.readString(hint))) throw new AssertionError("Wrong default AppID");
            } catch (IOException error) {
                throw new AssertionError(error);
            }
            return 9;
        });
        if (result != 9 || Files.exists(hint)) throw new AssertionError("AppID hint not cleaned up");
        try {
            initialize(root, () -> { throw new IllegalStateException("fake failure"); });
            throw new AssertionError("Test exception ignored");
        } catch (IllegalStateException expected) {
            if (Files.exists(hint)) throw new AssertionError("Hint left over after failure");
        }
        Files.writeString(hint, "480\n");
        initialize(root, () -> 0);
        if (!Files.readString(hint).equals("480\n")) throw new AssertionError("Pre-existing file overwritten");
        Files.writeString(hint, "1234");
        try {
            initialize(root, () -> ++initCounter);
            throw new AssertionError("Conflicting app ID accepted");
        } catch (IOException expected) {
            if (!"1234".equals(Files.readString(hint)) || initCounter != 0) throw new AssertionError("Conflict changed app");
        }
        Files.delete(hint);
        try {
            System.setProperty("s2w.appId", "1234");
            try (var unused = SteamLibrary.hint(root, SteamLibrary.expectedApp())) {
                if (Files.exists(hint)) throw new AssertionError("Hint for a different application");
            }
            for (String invalid : new String[]{"", "0", "-1", "bad"}) {
                System.setProperty("s2w.appId", invalid);
                try {
                    SteamLibrary.expectedApp();
                    throw new AssertionError("Invalid AppID accepted");
                } catch (SteamLibrary.Problem expected) {
                    if (!"app_setup".equals(expected.key)) throw expected;
                }
            }
        } finally {
            System.clearProperty("s2w.appId");
        }
        try (var opened = SteamLibrary.hint(root, SteamLibrary.expectedApp())) {
            Files.writeString(hint, "1234");
        }
        if (!Files.readString(hint).equals("1234")) throw new AssertionError("Modified hint was removed");
        Files.delete(hint);
        try {
            SteamLibrary.validate(new byte[]{1, 2, 3});
            throw new AssertionError("Untrusted DLL accepted");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("checksum")) throw expected;
        }
        libraryCache(root);
        System.out.println("PASS default AppID 480, hint lifecycle and conflicts, verified DLL cache, reuse and repair");
    }

    private static void libraryCache(Path root) throws IOException {
        Path cache = root.resolve(".s2w");
        // Simulate an upgrade from a profile that still has the 0.1.0 library.
        Path oldConfig = Files.createDirectories(root.resolve("config/s2w"));
        Path foreign = oldConfig.resolve("steam_api64.dll");
        Files.writeString(foreign, "unrelated");
        Path dll = SteamLibrary.libraryPath(root);
        try {
            if (!dll.startsWith(cache.toAbsolutePath())) throw new AssertionError("DLL outside mod cache");
            SteamLibrary.validate(Files.readAllBytes(dll));
            Files.setLastModifiedTime(dll, java.nio.file.attribute.FileTime.fromMillis(1600000000000L));
            var modified = Files.getLastModifiedTime(dll);
            if (!dll.equals(SteamLibrary.libraryPath(root)) || !modified.equals(Files.getLastModifiedTime(dll)))
                throw new AssertionError("Valid library was rewritten");
            Files.writeString(dll, "incomplete");
            SteamLibrary.validate(Files.readAllBytes(SteamLibrary.libraryPath(root)));
            if (!"unrelated".equals(Files.readString(foreign))) throw new AssertionError("Modified unrelated library");
            Files.delete(dll);
            Files.createDirectory(dll);
            try {
                SteamLibrary.libraryPath(root);
                throw new AssertionError("Non-regular native target accepted");
            } catch (SteamLibrary.Problem expected) {
                if (!"dll".equals(expected.key) || !Files.isDirectory(dll)) throw expected;
            }
        } finally {
            Files.deleteIfExists(dll);
            Files.delete(dll.getParent());
            Files.delete(cache);
            Files.delete(foreign);
            Files.delete(oldConfig);
            Files.delete(oldConfig.getParent());
        }
    }
}
