package hexacloud.core.utils.common;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #41: UTF-8 fast writer and JSON sniffing without extra copies.
 */
public class FastUtf8PrintWriterTest {

    @Test
    public void testEncodesUtf8AndDetectsJson() {
        FastUtf8PrintWriter writer = new FastUtf8PrintWriter();
        writer.print("  \n\t{\"name\":\"João\",\"emoji\":\"");
        writer.write(new char[]{0xD83D, 0xDE00});
        writer.print("\"}");
        writer.flush();

        byte[] bytes = writer.toBytes();
        String decoded = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        assertEquals("  \n\t{\"name\":\"João\",\"emoji\":\"\uD83D\uDE00\"}", decoded);
        assertTrue(writer.startsWithJson());
        assertTrue(FastUtf8PrintWriter.startsWithJson(bytes, 0, bytes.length));
    }

    @Test
    public void testNonJsonBodies() {
        FastUtf8PrintWriter writer = new FastUtf8PrintWriter();
        writer.print("   plain text");
        assertFalse(writer.startsWithJson());

        writer.reset();
        writer.print("[1,2,3]");
        assertTrue(writer.startsWithJson());

        writer.reset();
        writer.print("   ");
        assertFalse(writer.startsWithJson());

        assertFalse(FastUtf8PrintWriter.startsWithJson(null, 0, 0));
        assertFalse(FastUtf8PrintWriter.startsWithJson(new byte[0], 0, 0));
    }

    @Test
    public void testOversizedBufferIsShrunkOnReset() throws Exception {
        FastUtf8PrintWriter writer = new FastUtf8PrintWriter();
        char[] big = new char[20 * 1024];
        java.util.Arrays.fill(big, 'a');
        writer.write(big, 0, big.length);
        writer.flush();
        assertEquals(20 * 1024, writer.byteLength());

        Field sinkField = FastUtf8PrintWriter.class.getDeclaredField("sink");
        sinkField.setAccessible(true);
        Object sink = sinkField.get(writer);
        Field bufferField = sink.getClass().getDeclaredField("buffer");
        bufferField.setAccessible(true);
        assertTrue(((byte[]) bufferField.get(sink)).length > 16 * 1024);

        writer.reset();
        assertEquals(0, writer.byteLength());
        assertTrue(((byte[]) bufferField.get(sink)).length <= 16 * 1024,
                "buffer larger than 16KB should be shrunk back to the initial capacity");
    }
}
