package dev.mego.s2w.identity;

import com.mojang.authlib.GameProfile;
import dev.mego.s2w.session.Endpoint;
import dev.mego.s2w.session.Protocol;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** A world has a single integrated server. Serialize joins across rapid lobby restarts too. */
public final class ProfileBook {
    private static final Object WRITER = new Object();
    private static final int MAX_SIZE = 4 * 1024 * 1024;
    private final Path file;

    public ProfileBook(Path world) {
        file = world.resolve("s2w-players.properties");
    }

    /** Run off the game thread. Re-read before each admission so a stale instance cannot overwrite a new player. */
    public GameProfile resolve(long steam, String name, GameProfile owner) throws IOException {
        if (owner == null || steam == 0) throw new Endpoint.Refused("access");
        if (!Protocol.validName(name) || name.equalsIgnoreCase(owner.name())) throw new Endpoint.Refused("name");
        synchronized (WRITER) {
            var profiles = read();
            GameProfile old = profiles.get(steam);
            if (old != null) {
                if (owner.id().equals(old.id())) throw new Endpoint.Refused("access");
                if (!old.name().equalsIgnoreCase(name)) throw new Endpoint.Refused("profile");
                return old;
            }
            if (profiles.values().stream().anyMatch(p -> p.name().equalsIgnoreCase(name)))
                throw new Endpoint.Refused("name");
            var created = new GameProfile(UUID.randomUUID(), name);
            profiles.put(steam, created);
            save(profiles);
            return created;
        }
    }

    private Map<Long, GameProfile> read() throws IOException {
        Map<Long, GameProfile> profiles = new HashMap<>();
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return profiles;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_SIZE)
            throw new IOException("Invalid S2W profile book");
        // Properties normally discards earlier values when the same key appears twice.
        Properties data = new Properties() {
            @Override public synchronized Object put(Object key, Object value) {
                if (containsKey(key)) throw new IllegalArgumentException("Repeated SteamID");
                return super.put(key, value);
            }
        };
        try (var input = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            data.load(input);
            if (data.isEmpty()) throw new IOException("Empty S2W profile book");
            Set<UUID> ids = new HashSet<>();
            Set<String> names = new HashSet<>();
            for (String key : data.stringPropertyNames()) {
                long steam = Long.parseUnsignedLong(key);
                String[] parts = data.getProperty(key).split(",", -1);
                if (steam == 0 || !key.equals(Long.toUnsignedString(steam)) || parts.length != 2 ||
                        !Protocol.validName(parts[1])) throw new IOException("Malformed S2W profile");
                UUID id = UUID.fromString(parts[0]);
                if (!id.toString().equalsIgnoreCase(parts[0]) || id.equals(new UUID(0, 0)))
                    throw new IOException("Invalid S2W profile UUID");
                if (!ids.add(id) || !names.add(parts[1].toLowerCase(Locale.ROOT)))
                    throw new IOException("Duplicate S2W profile");
                profiles.put(steam, new GameProfile(id, parts[1]));
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Malformed S2W profile book", invalid);
        }
        return profiles;
    }

    private void save(Map<Long, GameProfile> profiles) throws IOException {
        Properties changes = new Properties();
        profiles.forEach((key, p) -> changes.setProperty(Long.toUnsignedString(key), p.id() + "," + p.name()));
        Path tmp = Files.createTempFile(file.getParent(), ".s2w-players", ".tmp");
        try {
            try (var out = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                changes.store(out, "Steam2World local profiles. Back up with the world.");
            }
            if (Files.size(tmp) > MAX_SIZE) throw new IOException("S2W profile book is full");
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
