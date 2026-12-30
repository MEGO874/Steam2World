package dev.mego.s2w.session;

import java.util.concurrent.CompletableFuture;

/** A per-connection capability. Never inferred from a Minecraft packet or an IP address. */
public final class Permit {
    private final long remote;
    private final String name;
    private final CompletableFuture<String> end = new CompletableFuture<>();

    Permit(long remote, String name) {
        this.remote = remote;
        this.name = name;
    }

    public long remote() { return remote; }
    public String name() { return name; }
    public boolean valid() { return !end.isDone(); }
    public String endReason() { return end.getNow(null); }

    /** An integrated server can stop before it processes a queued registration. */
    public void cancelOnRevoke(CompletableFuture<?> registration) {
        end.thenRun(() -> registration.cancel(false));
    }

    void revoke(String reason) { end.complete(reason); }
}
