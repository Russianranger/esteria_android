package io.github.russianranger.esteria.core.companion;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The bottom-screen companion's wire format, shared with the Esteria client's EsteriaCompanion extension
 * (wowdecomp_esteria Extensions/EsteriaCompanion). The app listens on a loopback port; the client connects
 * to the port in {@link #PORT_VARIABLE} and opens with a hello that carries the session's token from
 * {@link #TOKEN_VARIABLE}. A frame is a big-endian u32 length (the type byte and the payload), the type
 * byte and the payload:
 * <pre>
 *   client to app  'H'  "EC1 " token                          the first frame of every connection
 *                  'M'  UTF-8 JSON                            one EsteriaCompanion_Send from the add-on
 *                  'X'  u32 id, u16 w, u16 h, w*h*4 bytes     a texture, B G R A (w = h = 0: not available)
 *   app to client  'C'  UTF-8 text                            a command for the add-on
 *                  'T'  u32 id, u16 max, path                 a texture: the largest mip no wider than max
 * </pre>
 */
public final class CompanionWire {
    public static final int MAX_FRAME = 8 << 20;
    public static final int MAX_MESSAGE = 256 << 10;
    /** The app's own commands are short words and numbers. */
    public static final int MAX_COMMAND = 256;
    public static final int MAX_PATH = 240;
    public static final int MAX_TEXTURE_SIDE = 1024;
    public static final byte HELLO = 'H', MESSAGE = 'M', TEXTURE = 'X', COMMAND = 'C', TEXTURE_REQUEST = 'T';
    public static final String PORT_VARIABLE = "ESTERIA_COMPANION_PORT", TOKEN_VARIABLE = "ESTERIA_COMPANION_TOKEN";
    private static final String HELLO_PREFIX = "EC1 ";
    private static final int TOKEN_BYTES = 32;

    private CompanionWire() { }

    /** One frame as it arrived. */
    public static final class Frame {
        public final byte type;
        public final byte[] payload;
        public Frame(byte type, byte[] payload) { this.type = type; this.payload = payload; }
    }

    /** A texture the client decoded from its own files. */
    public static final class Texture {
        public final int id, width, height;
        private final byte[] payload;
        private Texture(int id, int width, int height, byte[] payload) {
            this.id = id; this.width = width; this.height = height; this.payload = payload;
        }
        /** False when the client has no such texture (or could not decode it). */
        public boolean available() { return width > 0 && height > 0; }
        /** Pixels as straight-alpha ARGB ints, row by row from the top. */
        public int[] argb() {
            int[] pixels = new int[width * height];
            for (int i = 0, at = 8; i < pixels.length; i++, at += 4) {
                pixels[i] = (payload[at + 3] & 255) << 24 | (payload[at + 2] & 255) << 16 | (payload[at + 1] & 255) << 8 | (payload[at] & 255);
            }
            return pixels;
        }
    }

    /** A fresh session token: 64 lowercase hex digits. */
    public static String newToken(SecureRandom random) {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        StringBuilder token = new StringBuilder(TOKEN_BYTES * 2);
        for (byte value : bytes) token.append(String.format(Locale.ROOT, "%02x", value & 255));
        return token.toString();
    }

    public static boolean validToken(String token) {
        if (token == null || token.length() != TOKEN_BYTES * 2) return false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return false;
        }
        return true;
    }

    /** The two variables the client's extension reads. */
    public static Map<String, String> environment(int port, String token) {
        if (port < 1 || port > 65535 || !validToken(token)) throw new IllegalArgumentException("Invalid companion endpoint");
        Map<String, String> environment = new TreeMap<>();
        environment.put(PORT_VARIABLE, Integer.toString(port));
        environment.put(TOKEN_VARIABLE, token);
        return environment;
    }

    /** True only for this session's hello; compared in constant time. */
    public static boolean helloMatches(Frame frame, String token) {
        if (frame == null || frame.type != HELLO || !validToken(token)) return false;
        byte[] expected = (HELLO_PREFIX + token).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, frame.payload);
    }

    /** The next frame, or null at the end of the stream between frames. */
    public static Frame read(InputStream in) throws IOException { return read(in, MAX_FRAME); }

    /** The hello frame: small, read before anything else is trusted. */
    public static Frame readHello(InputStream in) throws IOException { return read(in, 128); }

    private static Frame read(InputStream in, int max) throws IOException {
        int first = in.read();
        if (first < 0) return null;
        byte[] header = new byte[4];
        header[0] = (byte) first;
        readFully(in, header, 1, 3);
        long length = (header[0] & 255L) << 24 | (header[1] & 255L) << 16 | (header[2] & 255L) << 8 | (header[3] & 255L);
        if (length < 1 || length > max) throw new IOException("Companion frame length out of bounds");
        int type = in.read();
        if (type < 0) throw new EOFException("Companion frame ended early");
        byte[] payload = new byte[(int) length - 1];
        readFully(in, payload, 0, payload.length);
        return new Frame((byte) type, payload);
    }

    private static void readFully(InputStream in, byte[] buffer, int offset, int length) throws IOException {
        while (length > 0) {
            int count = in.read(buffer, offset, length);
            if (count < 0) throw new EOFException("Companion frame ended early");
            offset += count; length -= count;
        }
    }

    public static byte[] frame(byte type, byte[] payload) {
        if (payload.length + 1 > MAX_FRAME) throw new IllegalArgumentException("Companion frame too large");
        byte[] frame = new byte[5 + payload.length];
        int length = payload.length + 1;
        frame[0] = (byte) (length >>> 24); frame[1] = (byte) (length >>> 16); frame[2] = (byte) (length >>> 8); frame[3] = (byte) length;
        frame[4] = type;
        System.arraycopy(payload, 0, frame, 5, payload.length);
        return frame;
    }

    /** A command for the add-on: printable ASCII words. */
    public static byte[] command(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_COMMAND) throw new IllegalArgumentException("Invalid companion command");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 32 || c > 126) throw new IllegalArgumentException("Invalid companion command");
        }
        return frame(COMMAND, text.getBytes(StandardCharsets.US_ASCII));
    }

    /** A texture request; the path must pass {@link #texturePath}. */
    public static byte[] textureRequest(int id, int max, String path) {
        String normalized = texturePath(path);
        if (normalized == null || max < 0 || max > 65535) throw new IllegalArgumentException("Invalid companion texture request");
        byte[] name = normalized.getBytes(StandardCharsets.US_ASCII);
        byte[] payload = new byte[6 + name.length];
        payload[0] = (byte) (id >>> 24); payload[1] = (byte) (id >>> 16); payload[2] = (byte) (id >>> 8); payload[3] = (byte) id;
        payload[4] = (byte) (max >>> 8); payload[5] = (byte) max;
        System.arraycopy(name, 0, payload, 6, name.length);
        return frame(TEXTURE_REQUEST, payload);
    }

    /**
     * The extension's own rule (NormalizeTexturePath): a BLP file under Interface\, without "..", "\\",
     * drive letters, wildcards, quotes or control characters; "/" counts as "\" and a name without an
     * extension gets ".blp". Returns the normalized path (what the app sends, and its cache key), or null for
     * a path the client refuses. Only printable ASCII is sent.
     */
    public static String texturePath(String path) {
        if (path == null || path.isEmpty() || path.length() > MAX_PATH) return null;
        StringBuilder out = new StringBuilder(path.length() + 4);
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '/') c = '\\';
            if (c < 32 || c > 126 || c == ':' || c == '"' || c == '*' || c == '?') return null;
            out.append(c);
        }
        String normalized = out.toString();
        if (normalized.contains("..") || normalized.contains("\\\\")) return null;
        if (!normalized.regionMatches(true, 0, "Interface\\", 0, 10)) return null;
        int dot = normalized.lastIndexOf('.'), slash = normalized.lastIndexOf('\\');
        if (dot < 0 || dot < slash) normalized += ".blp";
        else if (!normalized.substring(dot).equalsIgnoreCase(".blp")) return null;
        // What is sent is this normalized path, which the client checks against the same bound.
        return normalized.length() <= MAX_PATH ? normalized : null;
    }

    /** A texture frame's contents, checked against its size. */
    public static Texture texture(Frame frame) throws IOException {
        if (frame.type != TEXTURE || frame.payload.length < 8) throw new IOException("Not a companion texture");
        byte[] p = frame.payload;
        int id = (p[0] & 255) << 24 | (p[1] & 255) << 16 | (p[2] & 255) << 8 | (p[3] & 255);
        int width = (p[4] & 255) << 8 | (p[5] & 255), height = (p[6] & 255) << 8 | (p[7] & 255);
        if (width > MAX_TEXTURE_SIDE || height > MAX_TEXTURE_SIDE || (width == 0) != (height == 0)
                || p.length - 8L != 4L * width * height)
            throw new IOException("Companion texture size differs from its frame");
        return new Texture(id, width, height, p);
    }
}
