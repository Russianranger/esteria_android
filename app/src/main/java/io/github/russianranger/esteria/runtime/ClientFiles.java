package io.github.russianranger.esteria.runtime;

import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Where the files of a client build lie: packaged in the APK below a folder of its assets, or in an imported
 * client package. The setups that install a client and its shader translator read either the same way, and pin
 * every byte of both.
 */
abstract class ClientFiles {
    abstract InputStream open(String name) throws IOException;
    abstract long length(String name) throws IOException;
    /** The file from {@code offset} on, for an interrupted copy that goes on. */
    abstract InputStream open(String name, long offset) throws IOException;

    /** A small file whole, or an exception when it is larger than {@code maximum}. */
    final byte[] small(String name, int maximum) throws IOException {
        try (InputStream input = open(name); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (output.size() + count > maximum) throw new IOException("Client metadata exceeds limit: " + name);
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    static ClientFiles packaged(AssetManager assets, String prefix) {
        return new ClientFiles() {
            @Override InputStream open(String name) throws IOException { return assets.open(prefix + name); }
            @Override long length(String name) throws IOException { try (AssetFileDescriptor descriptor = assets.openFd(prefix + name)) { return descriptor.getLength(); } }
            @Override InputStream open(String name, long offset) throws IOException {
                AssetFileDescriptor descriptor = assets.openFd(prefix + name);
                InputStream input = null;
                try {
                    if (offset < 0 || offset > descriptor.getLength()) throw new IOException("Invalid offset in " + name);
                    input = descriptor.createInputStream();
                    long remaining = offset;
                    while (remaining > 0) {
                        long skipped = input.skip(remaining);
                        if (skipped > 0) remaining -= skipped;
                        else if (input.read() < 0) throw new IOException(name + " ended before its resume offset");
                        else remaining--;
                    }
                    return input;
                } catch (IOException | RuntimeException error) {
                    if (input != null) input.close(); else descriptor.close();
                    throw error;
                }
            }
        };
    }

    static ClientFiles folder(Path folder) {
        return new ClientFiles() {
            private Path file(String name) throws IOException {
                Path file = folder.resolve(name);
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("The client package lacks " + name);
                return file;
            }
            @Override InputStream open(String name) throws IOException { return Files.newInputStream(file(name)); }
            @Override long length(String name) throws IOException { return Files.size(file(name)); }
            @Override InputStream open(String name, long offset) throws IOException {
                FileChannel channel = FileChannel.open(file(name), StandardOpenOption.READ);
                try {
                    if (offset < 0 || offset > channel.size()) throw new IOException("Invalid offset in " + name);
                    channel.position(offset);
                    return Channels.newInputStream(channel);
                } catch (IOException | RuntimeException error) { channel.close(); throw error; }
            }
        };
    }
}
