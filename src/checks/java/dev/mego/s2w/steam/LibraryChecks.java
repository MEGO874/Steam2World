package dev.mego.s2w.steam;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Does not load Steam or require a native binary. */
public final class LibraryChecks {
    private static int initCounter;

    private static int initialize(Path root, java.util.function.IntSupplier task) throws IOException {
        try (var hint = SteamLibrary.hint(root, true)) {
            return task.getAsInt();
        }
    }

    public static void run(Path root) throws IOException {
        Path hint = root.resolve("steam_appid.txt");
        int result = initialize(root, () -> {
            if (!Files.isRegularFile(hint)) throw new AssertionError("AppID hint not set");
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
        try (var unused = SteamLibrary.hint(root, false)) {
            if (Files.exists(hint)) throw new AssertionError("Hint in standard mode");
        }
        try (var opened = SteamLibrary.hint(root, true)) {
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
        System.out.println("PASS AppID lifecycle, existing files, collision, DLL pin");
    }
}
