package hexacloud.core.utils.common;

import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

/**
 * PrintWriter that encodes characters directly into a reusable UTF-8 byte
 * buffer, avoiding the {@code StringBuilder -> String -> byte[]} copies of the
 * previous fast-path response writers.
 *
 * <p>Not thread-safe; intended for per-request or thread-local use.</p>
 */
public class FastUtf8PrintWriter extends PrintWriter {
    private static final int DEFAULT_INITIAL_CAPACITY = 512;

    private static final int MAX_RETAINED_CAPACITY = 16 * 1024;

    private final Sink sink;

    public FastUtf8PrintWriter() {
        this(new Sink(DEFAULT_INITIAL_CAPACITY));
    }

    private FastUtf8PrintWriter(Sink sink) {
        super(sink, false);
        this.sink = sink;
    }

    /**
     * Clears buffered bytes and shrinks oversized buffers back to the default
     * capacity so long-lived IO threads do not retain large responses forever.
     */
    public void reset() {
        sink.reset();
        clearError();
    }

    /**
     * Returns a copy of the encoded UTF-8 bytes.
     */
    public byte[] toBytes() {
        sink.flushPendingSurrogate();
        byte[] out = new byte[sink.count];
        System.arraycopy(sink.buffer, 0, out, 0, sink.count);
        return out;
    }

    /**
     * Returns true when the first non-whitespace buffered byte is '{' or '['.
     */
    public boolean startsWithJson() {
        sink.flushPendingSurrogate();
        return startsWithJson(sink.buffer, 0, sink.count);
    }

    /**
     * Returns true when the first non-whitespace byte in the range is '{' or '['.
     */
    public static boolean startsWithJson(byte[] bytes, int offset, int length) {
        if (bytes == null) {
            return false;
        }
        int end = Math.min(bytes.length, offset + length);
        int i = offset;
        while (i < end && (bytes[i] & 0xFF) <= 0x20) {
            i++;
        }
        if (i >= end) {
            return false;
        }
        byte first = bytes[i];
        return first == '{' || first == '[';
    }

    /**
     * Returns the current number of buffered bytes.
     */
    public int byteLength() {
        return sink.count;
    }

    /**
     * Returns the internal buffer for zero-copy consumers. The caller must not
     * retain it after calling reset()/toBytes()/startsWithJson().
     */
    public byte[] internalBuffer() {
        sink.flushPendingSurrogate();
        return sink.buffer;
    }

    private static final class Sink extends Writer {
        private byte[] buffer;

        private int count;

        private final int initialCapacity;

        private char pendingHigh;

        private Sink(int initialCapacity) {
            this.initialCapacity = initialCapacity;
            this.buffer = new byte[initialCapacity];
        }

        private void reset() {
            count = 0;
            pendingHigh = 0;
            if (buffer.length > MAX_RETAINED_CAPACITY) {
                buffer = new byte[initialCapacity];
            }
        }

        private void ensure(int extra) {
            int needed = count + extra;
            if (needed <= buffer.length) {
                return;
            }
            int newCapacity = buffer.length;
            while (newCapacity < needed) {
                newCapacity <<= 1;
            }
            byte[] grown = new byte[newCapacity];
            System.arraycopy(buffer, 0, grown, 0, count);
            buffer = grown;
        }

        private void writeByte(int b) {
            buffer[count++] = (byte) b;
        }

        private void writeCodePoint(int cp) {
            if (cp <= 0x7F) {
                ensure(1);
                writeByte(cp);
            } else if (cp <= 0x7FF) {
                ensure(2);
                writeByte(0xC0 | (cp >> 6));
                writeByte(0x80 | (cp & 0x3F));
            } else if (cp <= 0xFFFF) {
                ensure(3);
                writeByte(0xE0 | (cp >> 12));
                writeByte(0x80 | ((cp >> 6) & 0x3F));
                writeByte(0x80 | (cp & 0x3F));
            } else {
                ensure(4);
                writeByte(0xF0 | (cp >> 18));
                writeByte(0x80 | ((cp >> 12) & 0x3F));
                writeByte(0x80 | ((cp >> 6) & 0x3F));
                writeByte(0x80 | (cp & 0x3F));
            }
        }

        private void writeChar(char c) {
            if (pendingHigh != 0) {
                char high = pendingHigh;
                pendingHigh = 0;
                if (Character.isLowSurrogate(c)) {
                    int cp = Character.toCodePoint(high, c);
                    writeCodePoint(cp);
                    return;
                }
                writeCodePoint('?');
            }
            if (Character.isHighSurrogate(c)) {
                pendingHigh = c;
            } else if (Character.isLowSurrogate(c)) {
                writeCodePoint('?');
            } else {
                writeCodePoint(c);
            }
        }

        private void flushPendingSurrogate() {
            if (pendingHigh != 0) {
                pendingHigh = 0;
                writeCodePoint('?');
            }
        }

        @Override
        public void write(int c) {
            writeChar((char) c);
        }

        @Override
        public void write(char[] cbuf, int off, int len) {
            int end = off + len;
            for (int i = off; i < end; i++) {
                writeChar(cbuf[i]);
            }
        }

        @Override
        public void write(String str, int off, int len) {
            int end = off + len;
            for (int i = off; i < end; i++) {
                writeChar(str.charAt(i));
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }
}
