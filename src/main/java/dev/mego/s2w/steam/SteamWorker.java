package dev.mego.s2w.steam;

import dev.mego.s2w.session.Endpoint;
import dev.mego.s2w.session.SessionEngine;
import dev.mego.s2w.session.SessionView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static dev.mego.s2w.session.SessionView.Phase.*;

/** One owner for all Steam calls. Load the SDK only when the user opens the Steam menu. */
public final class SteamWorker implements AutoCloseable {
    @FunctionalInterface
    interface Factory { Steam open(Path directory) throws IOException; }

    // An accepted start must either reach the engine or return its endpoint to the client.
    private record Job(Endpoint pending, Consumer<SessionEngine> action) {}

    private static final Logger LOG = LoggerFactory.getLogger("Steam2World");
    private final ArrayBlockingQueue<Job> jobs = new ArrayBlockingQueue<>(128);
    private final AtomicBoolean refreshFriends = new AtomicBoolean();
    private final Factory factory;
    private volatile SessionView view = SessionView.basic(OFF, "off");
    private volatile boolean stopping;
    private volatile boolean browsing;
    private Thread thread;

    public SteamWorker() { this(NativeSteam::open); }
    SteamWorker(Factory factory) { this.factory = factory; }

    public SessionView view() { return view; }

    public synchronized void start(Path gameDir) {
        if (stopping || thread != null) return;
        view = SessionView.basic(STARTING, "starting");
        thread = Thread.ofPlatform().name("S2W Steam").daemon(true).start(() -> run(gameDir));
    }

    private synchronized boolean enqueue(Endpoint pending, Consumer<SessionEngine> action) {
        var phase = view.phase();
        if (stopping || thread == null || phase == OFF || phase == STARTING || phase == ERROR) return false;
        return jobs.offer(new Job(pending, action));
    }

    public boolean host(Endpoint host, boolean inviteOnly) {
        return enqueue(host, engine -> engine.host(host, inviteOnly));
    }

    public boolean join(Endpoint guest, long lobby, long owner, String name) {
        return enqueue(guest, engine -> engine.join(guest, lobby, owner, name));
    }

    public boolean invite(long friend) { return enqueue(null, engine -> engine.invite(friend)); }
    public boolean kick(long guest) { return enqueue(null, engine -> engine.kick(guest)); }
    public void dismiss(SessionView.Invitation shown) { enqueue(null, engine -> engine.dismiss(shown)); }

    public void browsing(boolean active) {
        browsing = active;
        if (active) refresh();
    }

    public void refresh() { refreshFriends.set(true); }

    private void serve(Steam steam) throws InterruptedException {
        var engine = new SessionEngine(steam, () -> System.nanoTime() / 1_000_000L);
        try {
            long nextUi = 0;
            while (!stopping && !engine.shutdownRequested()) {
                if (refreshFriends.getAndSet(false)) engine.refresh();
                Job job = jobs.poll(view.phase() == IDLE ? 15 : 2, TimeUnit.MILLISECONDS);
                if (job != null) job.action().accept(engine);
                engine.tick(browsing);
                long now = System.nanoTime();
                if (job != null || now >= nextUi) {
                    view = engine.view();
                    nextUi = now + 50_000_000L;
                }
            }
        } finally {
            engine.stop("steam_offline");
        }
    }

    private void run(Path gameDir) {
        String reason = "steam_offline";
        try (var steam = factory.open(gameDir)) {
            serve(steam);
        } catch (SteamLibrary.Problem problem) {
            reason = problem.key;
            LOG.warn("Steam unavailable, reason={}, detail={}", reason, problem.getMessage());
        } catch (IOException | LinkageError | RuntimeException e) {
            LOG.error("Could not start or maintain the Steam session", e);
            reason = e instanceof LinkageError ? "dll" : "steam_error";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            var abandoned = new ArrayList<Job>();
            synchronized (this) {
                jobs.drainTo(abandoned);
                thread = null;
                view = stopping ? SessionView.basic(OFF, "off") : SessionView.basic(ERROR, reason);
            }
            for (Job job : abandoned) {
                if (job.pending() != null) job.pending().closed(reason);
            }
        }
    }

    @Override public void close() {
        Thread active;
        synchronized (this) {
            stopping = true;
            active = thread;
        }
        if (active != null && active != Thread.currentThread()) {
            try { active.join(1500); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }
}
