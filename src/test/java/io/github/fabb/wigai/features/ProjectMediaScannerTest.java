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

    /**
     * Build a float32 mono WAV from the given samples.
     */
    private static byte[] floatWav(float[] samples, int sampleRate) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int dataBytes = samples.length * 4;
        ByteBuffer fmt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        fmt.putShort((short) 3).putShort((short) 1).putInt(sampleRate)
            .putInt(sampleRate * 4).putShort((short) 4).putShort((short) 32);
        out.write("RIFF".getBytes());
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(4 + 8 + 16 + 8 + dataBytes).array());
        out.write("WAVE".getBytes());
        out.write("fmt ".getBytes());
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(16).array());
        out.write(fmt.array());
        out.write("data".getBytes());
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(dataBytes).array());
        ByteBuffer data = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (float s : samples) {
            data.putFloat(s);
        }
        out.write(data.array());
        return out.toByteArray();
    }

    @Test
    void describeWavEstimatesDecayOfOneShot() throws IOException {
        // 440 Hz sine with an exponential decay of exactly T60 = 1 second.
        int sr = 24000;
        float[] x = new float[(int) (1.5 * sr)];
        for (int i = 0; i < x.length; i++) {
            double t = (double) i / sr;
            x[i] = (float) (Math.sin(2 * Math.PI * 440 * t) * Math.pow(10, -3.0 * t));
        }
        Path wav = tempDir.resolve("decay.wav");
        Files.write(wav, floatWav(x, sr));

        Map<String, Object> info = ProjectMediaScanner.describeWav(wav);

        assertNull(info.get("loop_period_seconds"));
        Double t60 = (Double) info.get("estimated_t60_seconds");
        assertNotNull(t60, "expected a decay estimate");
        assertEquals(1.0, t60, 0.3);
        // ZCR-based brightness proxy should sit near the sine frequency.
        @SuppressWarnings("unchecked")
        var zcr = (java.util.List<Integer>) info.get("zcr_hz");
        assertEquals(440, zcr.get(0), 40);
    }

    @Test
    void describeWavDetectsLoopPeriod() throws IOException {
        // 0.1s noise bursts repeating every 1.0 second for 4 seconds.
        int sr = 24000;
        float[] x = new float[4 * sr];
        java.util.Random rng = new java.util.Random(42);
        for (int burst = 0; burst < 4; burst++) {
            int start = burst * sr;
            for (int i = 0; i < sr / 10; i++) {
                x[start + i] = (rng.nextFloat() * 2 - 1) * 0.8f;
            }
        }
        Path wav = tempDir.resolve("loop.wav");
        Files.write(wav, floatWav(x, sr));

        Map<String, Object> info = ProjectMediaScanner.describeWav(wav);

        Double period = (Double) info.get("loop_period_seconds");
        assertNotNull(period, "expected a loop period");
        assertEquals(1.0, period, 0.15);
        assertTrue((Double) info.get("loop_confidence") >= 0.5);
        @SuppressWarnings("unchecked")
        var env = (java.util.List<Double>) info.get("envelope_db");
        assertEquals(64, env.size());
    }
}
