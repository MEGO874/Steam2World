package dev.mego.s2w.transport;

import io.netty.buffer.ByteBuf;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;

/** One producer, one consumer. No retained Netty or SDK pointers cross threads. */
public final class ByteQueue {
    public static final int SLICE = 16 * 1024;
    public static final int LOW = 1024 * 1024;
    public static final int HIGH = 2 * LOW;
    public static final int LIMIT = 8 * LOW;
    private static final int TOTAL_LIMIT = 32 * LOW;
    private static final AtomicInteger TOTAL = new AtomicInteger();

    private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
    private int size;
    private boolean closed;

    private void reserve(int n, int parts) throws IOException {
        if (closed) throw new IOException("S2W channel closed");
        if (n > LIMIT - size || parts > 32768 - chunks.size()) throw new IOException("S2W peer queue full");
        if (TOTAL.addAndGet(n) > TOTAL_LIMIT) {
            TOTAL.addAndGet(-n);
            throw new IOException("S2W global queue full");
        }
        size += n;
    }

    public synchronized void write(ByteBuf data) throws IOException {
        int n = data.readableBytes();
        if (n == 0) return;
        reserve(n, (n + SLICE - 1) / SLICE);
        while (data.isReadable()) {
            byte[] part = new byte[Math.min(SLICE, data.readableBytes())];
            data.readBytes(part);
            chunks.add(part);
        }
    }

    /** Takes ownership of one received message. */
    public synchronized void offer(byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > SLICE) throw new IOException("Invalid S2W message size");
        reserve(bytes.length, 1);
        chunks.add(bytes);
    }

    /** Coalesce adjacent small writes, never exceed the maximum transport message. */
    public synchronized byte[] poll() {
        byte[] first = chunks.poll();
        if (first == null) return null;
        int n = first.length;
        if (!chunks.isEmpty() && chunks.peek().length <= SLICE - n) {
            int take = 0;
            for (byte[] piece : chunks) {
                if (piece.length > SLICE - n) break;
                n += piece.length;
                take++;
            }
            byte[] merged = new byte[n];
            System.arraycopy(first, 0, merged, 0, first.length);
            int offset = first.length;
            while (take-- > 0) {
                byte[] piece = chunks.remove();
                System.arraycopy(piece, 0, merged, offset, piece.length);
                offset += piece.length;
            }
            first = merged;
        }
        size -= n;
        TOTAL.addAndGet(-n);
        return first;
    }

    public synchronized int size() { return size; }

    public synchronized void close() {
        closed = true;
        chunks.clear();
        TOTAL.addAndGet(-size);
        size = 0;
    }
}
