package dev.mego.s2w.qa;

import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.LoggerFactory;

final class PermissionChecks {
    static final boolean COMMANDS = Boolean.getBoolean("s2w.qaCommands");

    static void verifyOwner(Minecraft client, String phase) throws Exception {
        var server = client.getSingleplayerServer();
        var player = client.player;
        if (server == null || player == null || !player.getUUID().equals(server.getSingleplayerProfile().id()))
            throw new AssertionError("Client is not the owner");
        if (player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER) != COMMANDS)
            throw new AssertionError("Incorrect client command access " + phase);
        CompletableFuture.runAsync(() -> check(server, phase, null), server).get(10, TimeUnit.SECONDS);
    }

    static void check(IntegratedServer server, String phase, ServerPlayer guest) {
        if (!server.isSameThread()) throw new AssertionError("Expected server thread");
        var owner = server.getSingleplayerProfile();
        var players = server.getPlayerList();
        if (guest == null && players.getPlayerCount() != 1)
            throw new AssertionError("Unexpected guests " + phase);
        var player = players.getPlayer(owner.id());
        if (player == null || !server.isSingleplayerOwner(player.nameAndId()) ||
                !owner.id().equals(player.getUUID()) || !owner.name().equals(player.nameAndId().name()))
            throw new AssertionError("Host identity changed " + phase);
        if (server.getWorldData().isAllowCommands() != COMMANDS || players.isOp(player.nameAndId()) != COMMANDS)
            throw new AssertionError("Unexpected operator state " + phase);
        int level = server.getProfilePermissions(player.nameAndId()).level().id();
        if (level != (COMMANDS ? 4 : 0) || player.permissions().hasPermission(Permissions.COMMANDS_OWNER) != COMMANDS)
            throw new AssertionError("Wrong permission level " + level);
        if (execute(server, player) != COMMANDS) throw new AssertionError("Owner command mismatch " + phase);
        if (guest != null) {
            if (!COMMANDS && players.getOps().get(player.nameAndId()) == null) {
                // The harness only runs in build/qa. Restore the initial operator list even if a check fails.
                try {
                    players.op(player.nameAndId());
                    if (!players.isOp(player.nameAndId()) ||
                            server.getProfilePermissions(player.nameAndId()).level().id() != 4 || !execute(server, player))
                        throw new AssertionError("Explicit owner OP not effective");
                } finally {
                    players.deop(player.nameAndId());
                }
                if (players.isOp(player.nameAndId()) || execute(server, player))
                    throw new AssertionError("Owner privileges survived deop");
                LoggerFactory.getLogger("S2W-QA").info("PASS temporary OP and deop for the owner in the QA world");
            }
            if (server.isSingleplayerOwner(guest.nameAndId()) || players.isOp(guest.nameAndId()) ||
                    server.getProfilePermissions(guest.nameAndId()).level().id() != 0 ||
                    guest.permissions().hasPermission(Permissions.COMMANDS_MODERATOR) || execute(server, guest))
                throw new AssertionError("Guest has elevated permissions");
        }
        LoggerFactory.getLogger("S2W-QA").info(
                "PASS {} owner=true op={} level={} /time query gametime={} guest={}",
                phase, COMMANDS, level, COMMANDS, guest == null ? "absent" : "denied");
    }

    private static boolean execute(IntegratedServer server, ServerPlayer player) {
        var success = new AtomicBoolean();
        var source = player.createCommandSourceStack().withSuppressedOutput().withCallback((ok, value) -> success.set(ok));
        server.getCommands().performPrefixedCommand(source, "time query gametime");
        return success.get();
    }
}
