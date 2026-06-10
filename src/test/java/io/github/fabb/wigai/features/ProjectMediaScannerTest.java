package io.github.fabb.wigai.features;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class ProjectMediaScannerTest {

    @TempDir
    Path tempDir;

    /**
     * Build a minimal RIFF/WAVE byte stream: fmt chunk + data chunk of the given size.
     */
    private static byte[] wavBytes(int channels, int sampleRate, int bitsPerSample, int dataBytes) throws IOException {
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer fmt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        fmt.putShort((short) 3); // IEEE float
        fmt.putShort((short) channels);
        fmt.putInt(sampleRate);
        fmt.putInt(byteRate);
        fmt.putShort((short) (channels * bitsPerSample / 8));
        fmt.putShort((short) bitsPerSample);

        int riffSize = 4 + 8 + 16 + 8 + dataBytes;
        out.write("RIFF".getBytes());
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(riffSize).array());
        out.write("WAVE".getBytes());
        out.write("fmt ".getBytes());
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(16).array());
        out.write(fmt.array());
        out.write("data".getBytes());
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(dataBytes).array());
        out.write(new byte[dataBytes]);
        return out.toByteArray();
    }

    @Test
    void describeWavReadsFormatAndDuration() throws IOException {
        // 2 channels, 48 kHz, 32-bit float, 2 seconds of audio
        int dataBytes = 48000 * 2 * 4 * 2;
        Path wav = tempDir.resolve("test.wav");
        Files.write(wav, wavBytes(2, 48000, 32, dataBytes));

        Map<String, Object> info = ProjectMediaScanner.describeWav(wav);

        assertEquals("test.wav", info.get("name"));
        assertEquals(48000, info.get("sample_rate"));
        assertEquals(2, info.get("channels"));
        assertEquals(32, info.get("bits_per_sample"));
        assertEquals(2.0, (Double) info.get("duration_seconds"), 0.001);
    }

    @Test
    void describeWavHandlesNonWavGracefully() throws IOException {
        Path notWav = tempDir.resolve("not.wav");
        Files.write(notWav, "this is not audio at all".getBytes());

        Map<String, Object> info = ProjectMediaScanner.describeWav(notWav);

        assertEquals("not-riff-wave", info.get("format"));
        assertNull(info.get("sample_rate"));
    }

    @Test
    void scanWithExplicitDirListsMedia() throws IOException {
        Path samples = tempDir.resolve("samples");
        Files.createDirectories(samples);
        Files.write(samples.resolve("a.wav"), wavBytes(1, 44100, 16, 44100 * 2));

        Map<String, Object> result = ProjectMediaScanner.scan(tempDir.toString());

        assertEquals("explicit", result.get("source"));
        @SuppressWarnings("unchecked")
        var sampleList = (java.util.List<Map<String, Object>>) result.get("samples");
        assertEquals(1, sampleList.size());
        assertEquals("a.wav", sampleList.get(0).get("name"));
        assertEquals(1.0, (Double) sampleList.get(0).get("duration_seconds"), 0.001);
    }

    @Test
    void scanRejectsMissingDir() {
        assertThrows(IOException.class,
            () -> ProjectMediaScanner.scan(tempDir.resolve("nope").toString()));
    }
}
