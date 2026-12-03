package com.kako.chan.mcloader.injector.bridge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Buffers a candidate response body in memory up to 1 MiB and spills larger payloads to a temporary
 * file so mid-stream truncation or read timeouts can fail over cleanly before exposing bytes to the caller.
 */
final class SpillBuffer {
    static final int MEMORY_LIMIT = 1024 * 1024;
    private static final int CHUNK_SIZE = 8192;

    private SpillBuffer() {}

    static SpillStream capture(HttpURLConnection conn, Path tempDir) throws IOException {
        long expectedLength = expectedContentLength(conn);
        InputStream source = null;
        OutputStream diskOut = null;
        Path tempFile = null;
        try {
            source = conn.getInputStream();
            ByteArrayOutputStream memory = new ByteArrayOutputStream(CHUNK_SIZE);
            byte[] chunk = new byte[CHUNK_SIZE];
            long totalBytes = 0L;
            int read;
            while ((read = source.read(chunk)) != -1) {
                if (read == 0) continue;
                totalBytes += read;
                if (diskOut == null) {
                    if (memory.size() + read <= MEMORY_LIMIT) {
                        memory.write(chunk, 0, read);
                    } else {
                        if (tempDir != null) {
                            Files.createDirectories(tempDir);
                            tempFile = Files.createTempFile(tempDir, "mcloader-injector-", ".tmp");
                        } else {
                            tempFile = Files.createTempFile("mcloader-injector-", ".tmp");
                        }
                        tempFile.toFile().deleteOnExit();
                        diskOut = Files.newOutputStream(tempFile);
                        memory.writeTo(diskOut);
                        memory = null;
                        diskOut.write(chunk, 0, read);
                    }
                } else {
                    diskOut.write(chunk, 0, read);
                }
            }
            if (diskOut != null) {
                diskOut.close();
                diskOut = null;
            }
            source.close();
            source = null;
            if (expectedLength >= 0L && totalBytes != expectedLength) {
                throw new EOFException("Premature EOF: expected " + expectedLength + " bytes, got " + totalBytes);
            }
            if (tempFile == null) {
                return new MemorySpillStream(memory.toByteArray());
            }
            InputStream fileIn = Files.newInputStream(tempFile);
            Path ownedTempFile = tempFile;
            tempFile = null;
            return new DiskSpillStream(fileIn, ownedTempFile);
        } catch (Throwable failure) {
            if (diskOut != null) {
                try {
                    diskOut.close();
                } catch (IOException ignored) {
                }
            }
            if (source != null) {
                try {
                    source.close();
                } catch (IOException ignored) {
                }
            }
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                }
            }
            if (failure instanceof IOException) throw (IOException) failure;
            if (failure instanceof RuntimeException) throw (RuntimeException) failure;
            if (failure instanceof Error) throw (Error) failure;
            throw new IOException(failure);
        }
    }

    private static long expectedContentLength(HttpURLConnection conn) {
        String contentEncoding = conn.getHeaderField("Content-Encoding");
        if (contentEncoding != null) {
            String trimmed = contentEncoding.trim();
            if (!trimmed.isEmpty() && !"identity".equalsIgnoreCase(trimmed)) {
                return -1L;
            }
        }
        String transferEncoding = conn.getHeaderField("Transfer-Encoding");
        if (transferEncoding != null && transferEncoding.toLowerCase(Locale.ROOT).contains("chunked")) {
            return -1L;
        }
        String rawLength = conn.getHeaderField("Content-Length");
        if (rawLength == null) return -1L;
        String trimmed = rawLength.trim();
        if (trimmed.isEmpty()) return -1L;
        try {
            long parsed = Long.parseLong(trimmed);
            return parsed >= 0L ? parsed : -1L;
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    abstract static class SpillStream extends InputStream {
        abstract void dispose();
    }

    private static final class MemorySpillStream extends SpillStream {
        private final ByteArrayInputStream delegate;

        MemorySpillStream(byte[] bytes) {
            this.delegate = new ByteArrayInputStream(bytes);
        }

        @Override public int read() { return delegate.read(); }
        @Override public int read(byte[] b, int off, int len) { return delegate.read(b, off, len); }
        @Override public long skip(long n) { return delegate.skip(n); }
        @Override public int available() { return delegate.available(); }
        @Override public boolean markSupported() { return delegate.markSupported(); }
        @Override public synchronized void mark(int readAheadLimit) { delegate.mark(readAheadLimit); }
        @Override public synchronized void reset() { delegate.reset(); }
        @Override public void close() throws IOException { delegate.close(); }
        @Override void dispose() {}
    }

    private static final class DiskSpillStream extends SpillStream {
        private final InputStream delegate;
        private final Path tempFile;
        private boolean closed;

        DiskSpillStream(InputStream delegate, Path tempFile) {
            this.delegate = delegate;
            this.tempFile = tempFile;
        }

        @Override public int read() throws IOException { return delegate.read(); }
        @Override public int read(byte[] b) throws IOException { return delegate.read(b); }
        @Override public int read(byte[] b, int off, int len) throws IOException { return delegate.read(b, off, len); }
        @Override public long skip(long n) throws IOException { return delegate.skip(n); }
        @Override public int available() throws IOException { return delegate.available(); }
        @Override public boolean markSupported() { return delegate.markSupported(); }
        @Override public synchronized void mark(int readlimit) { delegate.mark(readlimit); }
        @Override public synchronized void reset() throws IOException { delegate.reset(); }

        @Override
        public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                delegate.close();
            } finally {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                }
            }
        }

        @Override
        void dispose() {
            try {
                close();
            } catch (IOException ignored) {
            }
        }
    }
}
