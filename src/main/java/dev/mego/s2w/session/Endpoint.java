package dev.mego.s2w.session;

import dev.mego.s2w.transport.S2wChannel;
import java.util.concurrent.CompletableFuture;

/** Called only by the Steam worker. Implementations schedule game work asynchronously. */
public interface Endpoint {
    CompletableFuture<S2wChannel> attach(Permit permit);
    boolean active();
    void closed(String reason);

    final class Refused extends RuntimeException {
        public Refused(String code) { super(code); }
    }
}
