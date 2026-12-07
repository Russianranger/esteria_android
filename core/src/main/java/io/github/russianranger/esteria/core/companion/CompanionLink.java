package io.github.russianranger.esteria.core.companion;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The app's end of the companion link for one game session: a loopback port the Esteria client connects
 * to (its EsteriaCompanion extension, told the port and a fresh token through the client's environment).
 * A connection counts only after the session's hello; anything else on the port is closed. One client
 * connection is served at a time, and a newer one replaces it (the client reconnects after a restart).
 * Frames to the client go through one writer thread with a bounded queue, so the UI never waits on the
 * socket. The token and port never reach a log or a support bundle.
 */
public final class CompanionLink implements AutoCloseable {
    /** Called on the link's own threads. */
    public interface Events {
        void connected();
        void disconnected();
        void message(String json);
        void texture(CompanionWire.Texture texture);
        /** A launcher-log line (no token, no port). */
        void note(String line);
    }

    private static final int HELLO_TIMEOUT_MS = 5000, MAX_PENDING_HELLOS = 4, QUEUE_FRAMES = 1024, QUEUE_BYTES = 1 << 20;
    /**
     * IPv4 127.0.0.1, where the client's extension connects (as the client reaches the local realm at
     * 127.0.0.1:3724). Not InetAddress.getLoopbackAddress(): on Android that is IPv6 ::1, which an IPv4
     * connection never reaches (owner Thor report on v51: the client waited for the app all session).
     */
    public static final InetAddress ADDRESS = ipv4Loopback();

    private static InetAddress ipv4Loopback() {
        try {
            return InetAddress.getByAddress("localhost", new byte[] {127, 0, 0, 1});
        } catch (java.net.UnknownHostException impossible) {
            throw new AssertionError(impossible);
        }
    }
    private final ServerSocket server;
    private final String token;
    private final Events events;
    private final Thread acceptor, writer;
    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
    private final AtomicInteger pendingHellos = new AtomicInteger();
    private final AtomicLong accepted = new AtomicLong(), refused = new AtomicLong(), messages = new AtomicLong(),
        textures = new AtomicLong(), textureBytes = new AtomicLong(), commands = new AtomicLong(), dropped = new AtomicLong();
    private int queuedBytes;
    private Socket current;
    private long connection;
    private volatile boolean closed;

    private CompanionLink(ServerSocket server, String token, Events events) {
        this.server = server; this.token = token; this.events = events;
        acceptor = new Thread(this::accept, "esteria-companion-accept");
        writer = new Thread(this::write, "esteria-companion-write");
        acceptor.setDaemon(true); writer.setDaemon(true);
    }

    /** Listens on a free loopback port; the client is told it with {@link #environment()}. */
    public static CompanionLink open(Events events) throws IOException {
        ServerSocket server = new ServerSocket();
        try {
            server.bind(new InetSocketAddress(ADDRESS, 0), 4);
            CompanionLink link = new CompanionLink(server, CompanionWire.newToken(new SecureRandom()), events);
            link.acceptor.start();
            link.writer.start();
            return link;
        } catch (IOException | RuntimeException failure) {
            try { server.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    /** The client's two variables. */
    public Map<String, String> environment() { return CompanionWire.environment(server.getLocalPort(), token); }

    /** Where the link listens: always {@link #ADDRESS}. */
    public InetAddress address() { return server.getInetAddress(); }

    public synchronized boolean connected() { return current != null; }

    /** Queues a command for the add-on; false when no client is connected or the queue is full. */
    public boolean command(String text) {
        boolean queued = enqueue(CompanionWire.command(text));
        if (queued) commands.incrementAndGet();
        return queued;
    }

    /** Queues a texture request; the answer arrives through {@link Events#texture}. */
    public boolean requestTexture(int id, int max, String path) {
        return enqueue(CompanionWire.textureRequest(id, max, path));
    }

    private synchronized boolean enqueue(byte[] frame) {
        if (closed || current == null || queue.size() >= QUEUE_FRAMES || queuedBytes + frame.length > QUEUE_BYTES) {
            dropped.incrementAndGet();
            return false;
        }
        queue.add(frame);
        queuedBytes += frame.length;
        notifyAll();
        return true;
    }

    private void write() {
        while (true) {
            byte[] frame;
            Socket socket;
            long serving;
            synchronized (this) {
                while (!closed && (queue.isEmpty() || current == null)) {
                    try { wait(); } catch (InterruptedException interrupted) { if (closed) return; }
                }
                if (closed) return;
                frame = queue.poll();
                queuedBytes -= frame.length;
                socket = current;
                serving = connection;
            }
            try {
                OutputStream out = socket.getOutputStream();
                out.write(frame);
                out.flush();
            } catch (IOException failure) {
                drop(socket, serving);
            }
        }
    }

    private void accept() {
        while (!closed) {
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException failure) {
                if (!closed) events.note("Companion link stopped listening: " + failure.getClass().getSimpleName());
                return;
            }
            // Bound how many unauthenticated connections may wait for their hello at once.
            if (pendingHellos.incrementAndGet() > MAX_PENDING_HELLOS || !socket.getInetAddress().isLoopbackAddress()) {
                pendingHellos.decrementAndGet();
                refused.incrementAndGet();
                closeQuietly(socket);
                continue;
            }
            Thread reader = new Thread(() -> serve(socket), "esteria-companion-read");
            reader.setDaemon(true);
            reader.start();
        }
    }

    private void serve(Socket socket) {
        try {
            InputStream in;
            boolean greeted = false;
            try {
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(HELLO_TIMEOUT_MS);
                in = new BufferedInputStream(socket.getInputStream(), 64 << 10);
                greeted = CompanionWire.helloMatches(CompanionWire.readHello(in), token);
            } catch (IOException failure) {
                in = null;
            } finally {
                pendingHellos.decrementAndGet();
            }
            if (!greeted) {
                refused.incrementAndGet();
                events.note("Companion link refused a connection without this session's hello");
                closeQuietly(socket);
                return;
            }
            Socket previous;
            synchronized (this) {
                if (closed) { closeQuietly(socket); return; }
                previous = current;
                current = socket;
                connection++;
                queue.clear();
                queuedBytes = 0;
                notifyAll();
            }
            if (previous != null) closeQuietly(previous);
            accepted.incrementAndGet();
            events.note("Companion link: the game client connected");
            events.connected();
            socket.setSoTimeout(0);
            while (true) {
                CompanionWire.Frame frame = CompanionWire.read(in);
                if (frame == null) break;
                if (frame.type == CompanionWire.MESSAGE) {
                    if (frame.payload.length > CompanionWire.MAX_MESSAGE) throw new IOException("Companion message too long");
                    messages.incrementAndGet();
                    events.message(new String(frame.payload, StandardCharsets.UTF_8));
                } else if (frame.type == CompanionWire.TEXTURE) {
                    CompanionWire.Texture texture = CompanionWire.texture(frame);
                    textures.incrementAndGet();
                    textureBytes.addAndGet(frame.payload.length);
                    events.texture(texture);
                }
                // Other types are not the client's: ignored.
            }
        } catch (IOException | RuntimeException failure) {
            // The connection ends; the client reconnects on its own.
        }
        drop(socket, -1);
    }

    /** Ends a connection; only the current one changes the link's state. */
    private void drop(Socket socket, long serving) {
        boolean wasCurrent;
        synchronized (this) {
            wasCurrent = current == socket && (serving < 0 || serving == connection);
            if (wasCurrent) {
                current = null;
                queue.clear();
                queuedBytes = 0;
            }
        }
        closeQuietly(socket);
        if (wasCurrent && !closed) {
            events.note("Companion link: the game client disconnected");
            events.disconnected();
        }
    }

    /** Counts for the support bundle. */
    public Map<String, String> facts() {
        Map<String, String> facts = new TreeMap<>();
        facts.put("connected", Boolean.toString(connected()));
        facts.put("connections", Long.toString(accepted.get()));
        facts.put("refused", Long.toString(refused.get()));
        facts.put("messages", Long.toString(messages.get()));
        facts.put("textures", Long.toString(textures.get()));
        facts.put("textureKiB", Long.toString(textureBytes.get() >> 10));
        facts.put("commands", Long.toString(commands.get()));
        facts.put("dropped", Long.toString(dropped.get()));
        return facts;
    }

    @Override public void close() {
        Socket socket;
        synchronized (this) {
            if (closed) return;
            closed = true;
            socket = current;
            current = null;
            queue.clear();
            notifyAll();
        }
        try { server.close(); } catch (IOException ignored) { /* already closed */ }
        if (socket != null) closeQuietly(socket);
        writer.interrupt();
        try {
            acceptor.join(2000);
            writer.join(2000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Socket socket) {
        try { socket.close(); } catch (IOException ignored) { /* closing */ }
    }

}
