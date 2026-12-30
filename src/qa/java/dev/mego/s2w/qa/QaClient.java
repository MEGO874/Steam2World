package dev.mego.s2w.qa;

import dev.mego.s2w.S2wClient;
import dev.mego.s2w.client.SteamScreen;
import dev.mego.s2w.session.SessionView;
import dev.mego.s2w.session.Endpoint;
import dev.mego.s2w.session.SessionEngine;
import dev.mego.s2w.minecraft.GuestScreen;
import dev.mego.s2w.minecraft.HostWorld;
import dev.mego.s2w.steam.QaWire;
import java.nio.file.*;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.screens.BackupConfirmScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.client.multiplayer.chat.report.ReportEnvironment;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.*;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class QaClient implements ClientModInitializer {
    static final Logger LOG = LoggerFactory.getLogger("S2W-QA");
    public static volatile boolean preview;
    public static boolean guestPreview;
    public static boolean invitePreview;
    private static final boolean CONFLICT = Boolean.getBoolean("s2w.qaConflict");
    public static final String ROLE = System.getProperty("s2w.qaRole");
    static final Path ROOT = Path.of(System.getProperty("s2w.qaRoot"));
    private long start;
    private int stage;
    private long since;
    private boolean confirmed;
    private volatile boolean captured;
    private volatile boolean stop;
    private volatile String failure;
    private volatile boolean sent;
    private volatile boolean left;
    private static final String HOST_END = System.getProperty("s2w.qaHostEnd", "");
    private volatile boolean requestLoss;
    private volatile boolean played;
    private volatile SessionView view;
    private Thread worker;
    private static final String LEVEL = PermissionChecks.COMMANDS ? "S2wCommands" : "S2wQaWorld";
    private static final Path PROFILE = ROOT.resolve(PermissionChecks.COMMANDS ? "commands-profile" : "expected-profile");

    @Override public void onInitializeClient() {
        LOG.info("S2W QA started: {}", ROLE);
        var loader = FabricLoader.getInstance();
        boolean withApi = Boolean.getBoolean("s2w.qaWithApi");
        Path game = ROOT.resolve(ROLE);
        var mod = loader.getModContainer("s2w").orElseThrow().getOrigin();
        if (loader.isDevelopmentEnvironment() || mod.getKind() != ModOrigin.Kind.PATH ||
                mod.getPaths().size() != 1 || !mod.getPaths().getFirst().getParent().equals(game.resolve("mods")) ||
                !"jar".equals(S2wClient.class.getResource("S2wClient.class").getProtocol()) ||
                Files.exists(game.resolve("config/s2w/steam_api64.dll")) || Files.exists(game.resolve("steam_appid.txt")) ||
                System.getProperty("s2w.steamApi") != null || System.getProperty("s2w.appId") != null ||
                System.getProperty("s2w.spacewar") != null || loader.isModLoaded("fabric-api") != withApi)
            throw new AssertionError("Unexpected installation or developer override");
        for (String id : new String[]{"fabric-api-base", "fabric-lifecycle-events-v1",
                "fabric-screen-api-v1", "fabric-resource-loader-v1"}) {
            var origin = loader.getModContainer(id).orElseThrow().getOrigin();
            if (origin.getKind() != ModOrigin.Kind.NESTED || !withApi && !"s2w".equals(origin.getParentModId()))
                throw new AssertionError(id + " is not nested");
        }
        LOG.info("PASS production Fabric, S2W in mods, four nested dependencies, separate Fabric API={}", withApi);
        start = System.currentTimeMillis();
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            try {
                tick(client);
            } catch (Throwable error) {
                LOG.error("S2W QA FAILED", error);
                stop = true;
                stage = -1;
                client.stop();
            }
        });
    }


    private void finish(Minecraft mc) throws Exception {
        stage = -1;
        if (failure != null || worker != null && worker.isAlive()) throw new AssertionError("Worker did not exit cleanly");
        Files.writeString(mc.gameDirectory.toPath().resolve("s2w-qa-result"), System.getProperty("s2w.qaRun"));
        mc.stop();
    }

    private void capture(Minecraft mc, String name) {
        captured = false;
        String suffix = Boolean.getBoolean("s2w.qaCompact") ? "-small" : "";
        Screenshot.grab(mc.gameDirectory, "s2w-" + name + suffix + ".png", mc.gameRenderer.mainRenderTarget(), 1, m -> captured = true);
    }

    private static void press(Minecraft mc, String caption) {
        var screen = mc.gui.screen();
        var button = Screens.getWidgets(screen).stream()
                .filter(b -> b instanceof Button && b.active && b.getMessage().getString().equals(caption))
                .map(Button.class::cast).findFirst().orElseThrow(() -> new AssertionError("Button missing: " + caption));
        button.onPress(new KeyEvent(40, 13, 0, false));
    }

    private static ObjectSelectionList<?> selectFirst(Minecraft mc, String action) {
        var screen = mc.gui.screen();
        var list = Screens.getWidgets(screen).stream().filter(ObjectSelectionList.class::isInstance)
                .map(b -> (ObjectSelectionList<?>) b).findFirst().orElseThrow();
        if (list.children().size() != 3) throw new AssertionError("Duplicate or missing rows");
        screen.setFocused(list);
        list.setFocused(list.children().getFirst());
        if (Screens.getWidgets(screen).stream().noneMatch(b -> b.active &&
                b.getMessage().getString().equals(Component.translatable("s2w." + action).getString())))
            throw new AssertionError("Selection didn't enable " + action);
        return list;
    }

    private void menu(Minecraft mc, long time) throws Exception {
        var server = mc.getSingleplayerServer();
        var current = S2wClient.STEAM.view();
        if (current.phase() == SessionView.Phase.ERROR) throw new AssertionError(current.notice());
        if (stage == 1 && mc.player != null && mc.level != null && mc.gui.screen() == null) {
            stage = 2;
            since = time;
            mc.pauseGame(false);
        } else if (stage == 2 && time - since > 600 && mc.gui.screen() instanceof net.minecraft.client.gui.screens.PauseScreen) {
            capture(mc, "pause");
            preview = true;
            stage = 20;
        } else if (stage == 20 && captured) {
            press(mc, "Steam");
            since = time;
            stage = 3;
        } else if (stage == 3 && current.phase() == SessionView.Phase.IDLE && time - since > 1500 && mc.gui.screen() instanceof SteamScreen) {
            if (current.appId() != 480) throw new AssertionError("Test AppID");
            var mode = Screens.getWidgets(mc.gui.screen()).stream()
                    .filter(b -> b instanceof net.minecraft.client.gui.components.CycleButton<?>)
                    .map(b -> (net.minecraft.client.gui.components.CycleButton<?>)b).findFirst().orElseThrow();
            if (!Boolean.TRUE.equals(mode.getValue())) throw new AssertionError("Privacy default");
            mode.onPress(new KeyEvent(40, 13, 0, false));
            if (!Boolean.FALSE.equals(mode.getValue())) throw new AssertionError("Friends mode");
            mode.onPress(new KeyEvent(40, 13, 0, false));
            if (!Boolean.TRUE.equals(mode.getValue())) throw new AssertionError("Invite mode");
            capture(mc, "opening");
            stage = 30;
        } else if (stage == 30 && captured) {
            press(mc, Component.translatable("s2w.open").getString());
            stage = 4;
            since = time;
        } else if (stage == 4 && time - since > 8000) {
            if (!current.hosting()) {
                if (current.phase() == SessionView.Phase.IDLE) throw new AssertionError(current.notice());
                return;
            }
            if (server == null || !server.isPublished() || server.getPort() != -1 || server.isPaused() ||
                    current.lobby() == 0 || !current.guests().isEmpty()) throw new AssertionError("Bad host state");
            LOG.info("PASS pause menu, mode switch and private lobby with ticking world and no LAN");
            if (!current.inviteOnly()) throw new AssertionError("Wrong privacy");
            capture(mc, "hosting");
            stage = 40;
        } else if (stage == 40 && captured) {
            guestPreview = true;
            stage = 41;
            since = time;
        } else if (stage == 41 && time - since > 750) {
            var players = selectFirst(mc, "kick");
            if (!players.keyPressed(new KeyEvent(40, 13, 0, false)) || !(mc.gui.screen() instanceof ConfirmScreen))
                throw new AssertionError("Expected guest removal confirmation");
            stage = 42;
            since = time;
        } else if (stage == 42 && time - since > 500) {
            capture(mc, "remove");
            stage = 43;
        } else if (stage == 43 && captured) {
            guestPreview = false;
            press(mc, Component.translatable("gui.cancel").getString());
            if (!(mc.gui.screen() instanceof SteamScreen)) throw new AssertionError("Did not return to host screen");
            LOG.info("PASS keyboard selection, guest deduplication and kick cancellation");
            mc.gui.screen().onClose();
            stage = 5;
        } else if (stage == 5 && mc.gui.screen() instanceof net.minecraft.client.gui.screens.PauseScreen) {
            press(mc, "Steam");
            stage = 6;
        } else if (stage == 6 && mc.gui.screen() instanceof SteamScreen) {
            press(mc, Component.translatable("s2w.close").getString());
            stage = 7;
        } else if (stage == 7 && current.phase() == SessionView.Phase.IDLE) {
            if (HostWorld.current() != null || server == null || server.isPublished() || server.getPort() != -1)
                throw new AssertionError("Host still exposed");
            LOG.info("PASS reopened host controls and closed lobby without leaving singleplayer");
            mc.disconnectWithSavingScreen();
            finish(mc);
        }
    }

    private void tick(Minecraft client) throws Exception {
        long time = System.currentTimeMillis();
        if (stage < 0) return;
        if (stage == 0 && !client.gameDirectory.toPath().toRealPath().equals(ROOT.resolve(ROLE).toRealPath()))
            throw new AssertionError("Not a QA directory");
        if (failure != null) throw new AssertionError(failure);
        if (time - start > 180000) throw new AssertionError("Timeout on " + client.gui.screen());
        if (client.gui.overlay() != null) return;
        if (!"ui".equals(ROLE)) {
            if (ROLE.equals("host") || ROLE.equals("menu")) host(client, time);
            else guest(client, time);
            return;
        }
        if (stage == 0 && client.gui.screen() instanceof TitleScreen title) {
            if (Screens.getWidgets(title).stream().noneMatch(b -> b.getMessage().getString().equals("Steam") && b.active))
                throw new AssertionError("Steam title button missing");
            String join = "ru_ru".equals(System.getProperty("s2w.qaLanguage")) ? "Войти" : "Join";
            if (!join.equals(Component.translatable("s2w.join").getString())) throw new AssertionError("Missing translation");
            LOG.info("PASS Steam button in title screen and translated resources");
            since = time;
            stage = 100;
        } else if (stage == 100 && time - since >= 2500) {
            if (CONFLICT) Files.writeString(Path.of("steam_appid.txt"), "1234", StandardOpenOption.CREATE_NEW);
            capture(client, "title");
            stage = 101;
        } else if (stage == 101 && captured) {
            press(client, "Steam");
            stage = CONFLICT ? 102 : 1;
            since = time;
        } else if (stage == 102 && time - since > 1000) {
            var current = S2wClient.STEAM.view();
            if (current.phase() != SessionView.Phase.ERROR || !"appid".equals(current.notice()) ||
                    !"1234".equals(Files.readString(Path.of("steam_appid.txt"))))
                throw new AssertionError("Conflicting app ID not preserved");
            capture(client, "conflict");
            stage = 103;
        } else if (stage == 103 && captured) {
            Files.delete(Path.of("steam_appid.txt"));
            press(client, Component.translatable("s2w.retry").getString());
            LOG.info("PASS existing Steam hint preserved, retry requested");
            stage = 1;
            since = time;
        } else if (stage == 1 && time - since > 3000) {
            var view = S2wClient.STEAM.view();
            if (view.phase() == SessionView.Phase.STARTING || view.relay() != 100 && time - since < 15000) return;
            if (view.phase() != SessionView.Phase.IDLE || view.appId() != 480 ||
                    view.relay() != 100 || view.auth() != 100) throw new AssertionError(view.notice());
            if (Files.exists(Path.of("steam_appid.txt"))) throw new AssertionError("AppID hint left behind");
            LOG.info("PASS default AppID 480, SDR and authentication ready, temporary hint removed");
            since = time;
            stage = 10;
        } else if (stage == 10 && time - since > 500) {
            capture(client, "ui");
            stage = 2;
            since = time;
        } else if (stage == 2 && (captured || time - since > 8000)) {
            if (S2wClient.STEAM.view().phase() != SessionView.Phase.IDLE) throw new AssertionError("Steam not ready");
            preview = true;
            stage = 11;
            since = time;
        } else if (stage == 11 && time - since > 500) {
            selectFirst(client, "join");
            since = time;
            stage = 111;
        } else if (stage == 111 && time - since > 500) {
            capture(client, "friends");
            stage = 12;
        } else if (stage == 12 && captured) {
            press(client, Component.translatable("s2w.join_code").getString());
            stage = 13;
            since = time;
        } else if (stage == 13 && time - since > 500) {
            capture(client, "code");
            stage = 14;
        } else if (stage == 14 && captured) {
            var screen = client.gui.screen();
            var input = Screens.getWidgets(screen).stream()
                    .filter(net.minecraft.client.gui.components.EditBox.class::isInstance)
                    .map(net.minecraft.client.gui.components.EditBox.class::cast).findFirst().orElseThrow();
            input.setFocused(true);
            input.setValue("bad");
            if (!screen.keyPressed(new KeyEvent(40, 13, 0, false)) || client.gui.screen() != screen ||
                    S2wClient.STEAM.view().phase() != SessionView.Phase.IDLE)
                throw new AssertionError("Bad code not rejected");
            var join = Screens.getWidgets(screen).stream().filter(b -> b.getMessage().getString()
                    .equals(Component.translatable("s2w.join").getString())).findFirst().orElseThrow();
            if (join.active) throw new AssertionError("Bad lobby code enabled");
            input.setValue(Long.toString(0x0184000000000042L));
            if (!join.active) throw new AssertionError("Valid lobby code disabled");
            screen.onClose();
            LOG.info("PASS S2W UI + Steam initialization and lobby code validation");
            stage = 15;
            invitePreview = true;
            since = time;
        } else if (stage == 15 && time - since > 750) {
            if (!(client.gui.screen() instanceof ConfirmScreen)) throw new AssertionError("No invite prompt");
            capture(client, "invite");
            stage = 16;
        } else if (stage == 16 && captured) {
            invitePreview = false;
            press(client, Component.translatable("gui.cancel").getString());
            if (!(client.gui.screen() instanceof SteamScreen)) throw new AssertionError("Did not return to friend list");
            client.gui.screen().onClose();
            if (!(client.gui.screen() instanceof TitleScreen)) throw new AssertionError("Lost title screen");
            client.gui.setScreen(new JoinMultiplayerScreen(client.gui.screen()));
            stage = 17;
            since = time;
        } else if (stage == 17 && time - since > 750) {
            var screen = client.gui.screen();
            int width = screen.width;
            for (int w : new int[] {width + 48, width}) {
                screen.resize(w, screen.height);
                var entries = Screens.getWidgets(screen).stream()
                        .filter(b -> b.getMessage().getString().equals("Steam")).toList();
                if (entries.size() != 1 || entries.getFirst().getRight() != w - 6)
                    throw new AssertionError("Unexpected Steam button after resize " + w + " count=" + entries.size());
            }
            capture(client, "multiplayer");
            stage = 18;
        } else if (stage == 18 && captured) {
            press(client, "Steam");
            if (!(client.gui.screen() instanceof SteamScreen)) throw new AssertionError("No Steam in multiplayer");
            client.gui.screen().onClose();
            if (!(client.gui.screen() instanceof JoinMultiplayerScreen)) throw new AssertionError("Lost server list");
            client.gui.screen().onClose();
            LOG.info("PASS selection, invite cancellation, multiplayer menu and back navigation");
            finish(client);
        }
    }

    private void runWire(Endpoint endpoint, boolean host, String name) {
        worker = Thread.ofPlatform().name("S2W QA peer").daemon(true).start(() -> {
            try (var wire = new QaWire(ROOT, host)) {
                SessionEngine engine = new SessionEngine(wire, () -> System.nanoTime() / 1_000_000L);
                try {
                    if (host) engine.host(endpoint, true);
                    else engine.join(endpoint, wire.lobby(), wire.hostId(), name);
                    boolean invited = false;
                    boolean hostActionDone = false;
                    while (!stop) {
                        if (requestLoss) wire.timeout();
                        if (played && !host) wire.notifyPlay();
                        if (host && wire.played() && !hostActionDone) {
                            hostActionDone = true;
                            if ("kick".equals(HOST_END)) engine.kick(QaWire.GUEST);
                            else if ("close".equals(HOST_END)) endpoint.closed("closed");
                            else throw new AssertionError("Use matching hostEnd on both clients");
                        }
                        engine.tick(false);
                        view = engine.view();
                        if (host && view.hosting() && !invited) {
                            invited = true;
                            engine.invite(QaWire.GUEST);
                            LOG.info("PASS private Spacewar lobby and integrated host ready");
                        }
                        if (host && wire.gone()) left = true;
                        if (view.phase() == SessionView.Phase.IDLE && !stop) {
                            if (host && hostActionDone && "close".equals(HOST_END)) {
                                if (HostWorld.current() != null) throw new AssertionError("Host still published");
                                left = true;
                                LOG.info("PASS host closed lobby while guest was playing");
                                break;
                            }
                            if ((requestLoss || played) && expectedDisconnect().equals(view.notice())) break;
                            throw new AssertionError("Session ended: " + view.notice());
                        }
                        Thread.sleep(2);
                    }
                } finally { engine.stop("closed"); }
            } catch (Throwable e) {
                LOG.error("QA transport error", e);
                failure = e.toString();
            }
        });
    }

    private void host(Minecraft mc, long time) throws Exception {
        if (stage == 0 && mc.gui.screen() instanceof TitleScreen title) {
            stage = 1;
            if (Files.exists(mc.gameDirectory.toPath().resolve("saves/" + LEVEL + "/level.dat"))) {
                mc.createWorldOpenFlows().openWorld(LEVEL, () -> failure = "Failed to reopen QA world");
            } else {
                var settings = new LevelSettings(LEVEL, GameType.SURVIVAL,
                        LevelSettings.DifficultySettings.DEFAULT, PermissionChecks.COMMANDS, WorldDataConfiguration.DEFAULT);
                mc.createWorldOpenFlows().createFreshLevel(LEVEL, settings, new WorldOptions(264, false, false),
                        WorldPresets::createTestWorldDimensions, title);
            }
            return;
        }
        // The game marks its built-in test dimension as experimental. Only proceed in this disposable save.
        if (stage == 1 && !confirmed && mc.gui.screen() instanceof BackupConfirmScreen confirm &&
                mc.gameDirectory.toPath().toRealPath().equals(ROOT.resolve(ROLE).toRealPath())) {
            String skip = Component.translatable("selectWorld.backupJoinSkipButton").getString();
            var action = Screens.getWidgets(confirm).stream().filter(Button.class::isInstance)
                    .map(Button.class::cast).filter(b -> b.getMessage().getString().equals(skip)).findFirst().orElseThrow();
            if (action.active) {
                confirmed = true;
                LOG.info("Reopening the experimental QA dimension");
                action.onPress(new KeyEvent(40, 13, 0, false));
            }
            return;
        }
        if (ROLE.equals("menu")) { menu(mc, time); return; }
        if (stage == 1 && mc.player != null && mc.level != null && mc.gui.screen() == null) {
            PermissionChecks.verifyOwner(mc, "before");
            var host = HostWorld.start(mc);
            if (!host.server().isPublished() || host.server().getPort() != -1) throw new AssertionError("Publication");
            LOG.info("PASS world active without LAN listener");
            runWire(host, true, null);
            stage = 2;
        }
        if (stage == 2) {
            var server = mc.getSingleplayerServer();
            if (server == null) throw new AssertionError("Host world closed");
            if (!sent) server.execute(() -> {
                if (sent) return;
                var guest = server.getPlayerList().getPlayerByName("S2wGuest");
                if (guest == null) return;
                try {
                    PermissionChecks.check(server, "during", guest);
                    var path = PROFILE;
                    if (Files.exists(path)) {
                        if (!guest.getUUID().toString().equals(Files.readString(path))) throw new AssertionError("Identity changed");
                        if (!hasItem(guest.getInventory().getItem(0))) throw new AssertionError("Inventory missing after reconnect");
                        LOG.info("PASS returning offline guest kept UUID and inventory");
                    } else {
                        Files.writeString(path, guest.getUUID().toString());
                        guest.getInventory().setItem(0, new ItemStack(Items.DIAMOND, 3));
                        LOG.info("PASS guest entered server, issued test stack");
                    }
                    sent = true;
                } catch (Throwable e) { failure = e.toString(); }
            });
            if (left) {
                if (!sent) throw new AssertionError("Guest left before PLAY");
                if ("kick".equals(HOST_END)) {
                    if (!view.hosting() || !view.guests().isEmpty() || !server.isPublished())
                        throw new AssertionError("Kick closed the world or left a connection");
                    LOG.info("PASS kick removed guest and kept the lobby open");
                }
                since = time;
                stage = 3;
            }
        }
        if (stage == 3 && time - since > 2500) {
            stop = true;
            worker.join(5000);
            if (HostWorld.current() != null || mc.getSingleplayerServer().isPublished()) throw new AssertionError("Host still published");
            PermissionChecks.verifyOwner(mc, "after");
            mc.disconnectWithSavingScreen();
            LOG.info("PASS host cleanup and save");
            finish(mc);
        }
    }

    private static boolean hasItem(ItemStack stack) {
        return stack.getItem() == Items.DIAMOND && stack.getCount() == 3;
    }

    private void guest(Minecraft mc, long time) throws Exception {
        if (stage == 0 && mc.gui.screen() instanceof TitleScreen title && Files.exists(ROOT.resolve("port"))) {
            mc.disconnectWithProgressScreen(false);
            mc.prepareForMultiplayer();
            mc.updateReportEnvironment(ReportEnvironment.thirdParty("s2w.invalid"));
            GuestScreen screen = new GuestScreen(title);
            mc.gui.setScreen(screen);
            runWire(screen, false, mc.getUser().getName());
            stage = 1;
        }
        if (stage == 1 && mc.level != null && mc.player != null && mc.gui.screen() == null &&
                hasItem(mc.player.getInventory().getItem(0))) {
            if (!mc.player.getUUID().toString().equals(Files.readString(PROFILE)))
                throw new AssertionError("Client profile differs from server");
            if (mc.player.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_MODERATOR))
                throw new AssertionError("Guest sees operator commands");
            LOG.info("PASS guest PLAY, world loaded, UUID and inventory synchronized");
            since = time;
            stage = 2;
        }
        if (stage == 2 && time - since > 4000) {
            Screenshot.grab(mc.gameDirectory, "s2w-play.png", mc.gameRenderer.mainRenderTarget(), 1, message -> captured = true);
            since = time;
            stage = 3;
        }
        if (stage == 3 && (captured || time - since > 5000)) {
            if (Boolean.getBoolean("s2w.qaCut") || !HOST_END.isEmpty()) {
                if (HOST_END.isEmpty()) requestLoss = true;
                else played = true;
                since = time;
                stage = 4;
                return;
            }
            stop = true;
            mc.disconnectWithProgressScreen();
            worker.join(5000);
            LOG.info("PASS guest disconnect");
            finish(mc);
        }
        if (stage == 4) {
            if (mc.gui.screen() instanceof net.minecraft.client.gui.screens.DisconnectedScreen screen) {
                String details = screen.getNarrationMessage().getString();
                if (!details.contains(Component.translatable("s2w.status." + expectedDisconnect()).getString()))
                    throw new AssertionError("Wrong disconnect reason: " + details);
                worker.join(5000);
                LOG.info("PASS vanilla disconnect screen shows {}", expectedDisconnect());
                finish(mc);
            } else if (time - since > 12000) throw new AssertionError("No disconnect screen");
        }
    }
    private static String expectedDisconnect() {
        return switch (HOST_END) {
            case "kick" -> "kicked";
            case "close" -> "host_left";
            default -> "link_timeout";
        };
    }
}
