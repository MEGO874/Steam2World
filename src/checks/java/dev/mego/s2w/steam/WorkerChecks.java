package dev.mego.s2w.steam;

import dev.mego.s2w.session.Endpoint;
import dev.mego.s2w.session.Permit;
import dev.mego.s2w.session.SessionView;
import dev.mego.s2w.transport.S2wChannel;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Hold a callback open to reproduce shutdown with a world waiting in the worker queue. */
public final class WorkerChecks {
    private static final class Waiting implements Endpoint {
        final CompletableFuture<String> closed = new CompletableFuture<>();

        @Override public boolean active() { return !closed.isDone(); }
        @Override public void closed(String reason) {
            if (!closed.complete(reason)) throw new AssertionError("Closed twice");
        }
        @Override public CompletableFuture<S2wChannel> attach(Permit permit) {
            throw new AssertionError("Unexpected channel");
        }
    }

    @SuppressWarnings("unchecked")
    public static void run(Path root) throws Exception {
        var block = new AtomicBoolean();
        var paused = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var fake = (Steam) Proxy.newProxyInstance(Steam.class.getClassLoader(), new Class<?>[] {Steam.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "status" -> new Steam.Status(1, 480, true, 100, 100);
                    case "pump" -> {
                        if (block.get()) {
                            paused.countDown();
                            if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("Callback timeout");
                            ((Consumer<Steam.Event>) args[0]).accept(new Steam.Shutdown());
                        }
                        yield null;
                    }
                    case "close" -> null;
                    default -> throw new AssertionError("Unexpected Steam method " + method.getName());
                });
        var offline = new AtomicBoolean(true);
        try (var worker = new SteamWorker(path -> {
            if (offline.get()) throw new SteamLibrary.Problem("steam_offline", "Test client offline");
            return fake;
        })) {
            worker.start(root);
            await(worker, SessionView.Phase.ERROR);
            if (!"steam_offline".equals(worker.view().notice())) throw new AssertionError("Missing startup message");
            offline.set(false);
            worker.start(root);
            await(worker, SessionView.Phase.IDLE);
            block.set(true);
            if (!paused.await(5, TimeUnit.SECONDS)) throw new AssertionError("No callbacks");
            var host = new Waiting();
            var guest = new Waiting();
            if (!worker.host(host, true) || !worker.join(guest, 3, 2, "Guest")) throw new AssertionError("Not queued");
            block.set(false);
            resume.countDown();
            for (var endpoint : new Waiting[]{host, guest}) {
                if (!"steam_offline".equals(endpoint.closed.get(5, TimeUnit.SECONDS)))
                    throw new AssertionError("Missing Steam shutdown reason");
            }
            if (worker.host(host, true)) throw new AssertionError("Queued after shutdown");
            worker.start(root);
            await(worker, SessionView.Phase.IDLE);
        } finally {
            resume.countDown();
        }
        System.out.println("PASS Steam offline startup, retry, shutdown with queued host and guest, clean restart");
    }

    private static void await(SteamWorker worker, SessionView.Phase expected) throws InterruptedException {
        long start = System.nanoTime();
        while (worker.view().phase() != expected) {
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(5))
                throw new AssertionError("Worker state " + worker.view().phase());
            Thread.sleep(10);
        }
    }
}
