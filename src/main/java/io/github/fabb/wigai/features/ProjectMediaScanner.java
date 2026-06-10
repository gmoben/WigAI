package io.github.fabb.wigai.features;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Scans the current project's media folders on disk (samples, multi-samples, wavetables).
 *
 * The Bitwig controller API does not expose sample file information, but the extension
 * process can read the filesystem: Bitwig materializes an opened template's or unsaved
 * project's media under the user configuration directory in "temp-projects/&lt;uuid&gt;/",
 * and saved projects keep their media next to the .bwproject file. The scanner reads WAV
 * headers (format, duration) and .multisample archives (metadata, zone count) directly.
 */
public final class ProjectMediaScanner {

    private static final String[] MEDIA_DIR_NAMES = {"samples", "multi-samples", "wavetables"};

    private ProjectMediaScanner() {
        // static utility
    }

    /**
     * Scan a project media directory.
     *
     * @param projectDirOverride optional explicit project directory (a directory that
     *                           contains samples/, multi-samples/ or wavetables/); when
     *                           null, the newest non-empty temp-project is used
     * @return a map with the resolved directory and the media file listings
     */
    public static Map<String, Object> scan(String projectDirOverride) throws IOException {
        Map<String, Object> result = new LinkedHashMap<>();

        Path projectDir;
        if (projectDirOverride != null && !projectDirOverride.trim().isEmpty()) {
            projectDir = Path.of(projectDirOverride.trim());
            if (!Files.isDirectory(projectDir)) {
                throw new IOException("Not a directory: " + projectDir);
            }
            result.put("source", "explicit");
        } else {
            projectDir = findNewestTempProject();
            if (projectDir == null) {
                throw new IOException("No project media found. Bitwig only materializes media for "
                    + "templates and unsaved projects under temp-projects; for a saved project, pass "
                    + "its directory (the folder containing the .bwproject file) as project_dir.");
            }
            result.put("source", "temp-project");
        }
        result.put("project_dir", projectDir.toString());

        List<Map<String, Object>> samples = new ArrayList<>();
        List<Map<String, Object>> multisamples = new ArrayList<>();
        List<Map<String, Object>> wavetables = new ArrayList<>();
        for (String dirName : MEDIA_DIR_NAMES) {
            Path dir = projectDir.resolve(dirName);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
                for (Path file : stream) {
                    if (!Files.isRegularFile(file)) {
                        continue;
                    }
                    String name = file.getFileName().toString();
                    String lower = name.toLowerCase();
                    if (lower.endsWith(".wav")) {
                        samples.add(describeWav(file));
                    } else if (lower.endsWith(".multisample")) {
                        multisamples.add(describeMultisample(file));
                    } else if ("wavetables".equals(dirName) || lower.endsWith(".wt")) {
                        wavetables.add(describePlainFile(file));
                    } else {
                        samples.add(describePlainFile(file));
                    }
                }
            }
        }
        samples.sort(Comparator.comparing(m -> (String) m.get("name")));
        multisamples.sort(Comparator.comparing(m -> (String) m.get("name")));
        wavetables.sort(Comparator.comparing(m -> (String) m.get("name")));

        result.put("samples", samples);
        result.put("multisamples", multisamples);
        result.put("wavetables", wavetables);
        return result;
    }

    /**
     * Locate the newest temp-project directory that contains any media folder.
     */
    private static Path findNewestTempProject() throws IOException {
        Path newest = null;
        long newestTime = Long.MIN_VALUE;
        for (Path base : bitwigConfigCandidates()) {
            Path tempProjects = base.resolve("temp-projects");
            if (!Files.isDirectory(tempProjects)) {
                continue;
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(tempProjects)) {
                for (Path candidate : stream) {
                    if (!Files.isDirectory(candidate) || !hasMediaContent(candidate)) {
                        continue;
                    }
                    long mtime = Files.getLastModifiedTime(candidate).toMillis();
                    if (mtime > newestTime) {
                        newestTime = mtime;
                        newest = candidate;
                    }
                }
            }
        }
        return newest;
    }

    /**
     * Standard Bitwig user configuration directories per platform.
     */
    private static List<Path> bitwigConfigCandidates() {
        List<Path> candidates = new ArrayList<>();
        String home = System.getProperty("user.home", "");
        candidates.add(Path.of(home, ".BitwigStudio"));
        candidates.add(Path.of(home, "Library", "Application Support", "Bitwig", "Bitwig Studio"));
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null) {
            candidates.add(Path.of(localAppData, "Bitwig Studio"));
        }
        return candidates;
    }

    private static boolean hasMediaContent(Path projectDir) {
        for (String dirName : MEDIA_DIR_NAMES) {
            Path dir = projectDir.resolve(dirName);
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
                if (stream.iterator().hasNext()) {
                    return true;
                }
            } catch (IOException ignored) {
                // missing or unreadable media folder; check the next one
            }
        }
        return false;
    }

    private static Map<String, Object> describePlainFile(Path file) throws IOException {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", file.getFileName().toString());
        info.put("size_bytes", Files.size(file));
        return info;
    }

    // Windowed analysis resolution: internal windows for loop/decay detection, and the
    // downsampled trajectory length included in the response.
    private static final int ANALYSIS_WINDOWS = 256;
    private static final int TRAJECTORY_POINTS = 64;
    private static final double SILENCE_FLOOR_DB = -90.0;

    /**
     * Read a WAV file's fmt chunk and data to report its audio format, duration, and
     * temporal analysis: a level envelope, a zero-crossing-rate (brightness proxy)
     * trajectory, a loop period detected via envelope autocorrelation, and an estimated
     * T60 decay time for one-shot material.
     */
    static Map<String, Object> describeWav(Path file) throws IOException {
        Map<String, Object> info = describePlainFile(file);
        try (InputStream in = new java.io.BufferedInputStream(Files.newInputStream(file), 1 << 16)) {
            byte[] header = in.readNBytes(12);
            if (header.length < 12
                    || !"RIFF".equals(new String(header, 0, 4))
                    || !"WAVE".equals(new String(header, 8, 4))) {
                info.put("format", "not-riff-wave");
                return info;
            }
            Integer formatTag = null;
            Integer channels = null;
            Integer sampleRate = null;
            Integer bitsPerSample = null;
            Integer byteRate = null;
            Integer blockAlign = null;
            Long dataSize = null;
            WavAnalysis analysis = null;
            // Walk chunks until both fmt and data have been seen (or the stream ends).
            while (channels == null || dataSize == null) {
                byte[] chunkHeader = in.readNBytes(8);
                if (chunkHeader.length < 8) {
                    break;
                }
                String chunkId = new String(chunkHeader, 0, 4);
                long chunkSize = ByteBuffer.wrap(chunkHeader, 4, 4)
                    .order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
                if ("fmt ".equals(chunkId)) {
                    byte[] fmt = in.readNBytes((int) Math.min(chunkSize, 64));
                    if (fmt.length >= 16) {
                        ByteBuffer b = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN);
                        formatTag = b.getShort() & 0xFFFF;
                        channels = (int) b.getShort();
                        sampleRate = b.getInt();
                        byteRate = b.getInt();
                        blockAlign = (int) b.getShort();
                        bitsPerSample = (int) b.getShort();
                        // WAVE_FORMAT_EXTENSIBLE: the real format tag leads the sub-format GUID.
                        if (formatTag == 0xFFFE && fmt.length >= 26) {
                            formatTag = ByteBuffer.wrap(fmt, 24, 2).order(ByteOrder.LITTLE_ENDIAN).getShort() & 0xFFFF;
                        }
                    }
                    skipFully(in, chunkSize - Math.min(chunkSize, 64) + (chunkSize % 2));
                } else if ("data".equals(chunkId)) {
                    dataSize = chunkSize;
                    if (formatTag != null && blockAlign != null && blockAlign > 0 && sampleRate != null
                            && isDecodableFormat(formatTag, bitsPerSample)) {
                        analysis = analyzeData(in, chunkSize, formatTag, channels, sampleRate,
                            bitsPerSample, blockAlign);
                        skipFully(in, chunkSize % 2);
                    } else {
                        skipFully(in, chunkSize + (chunkSize % 2));
                    }
                } else {
                    skipFully(in, chunkSize + (chunkSize % 2));
                }
            }
            if (sampleRate != null) {
                info.put("sample_rate", sampleRate);
                info.put("channels", channels);
                info.put("bits_per_sample", bitsPerSample);
                if (dataSize != null && byteRate != null && byteRate > 0) {
                    info.put("duration_seconds", Math.round(dataSize * 1000.0 / byteRate) / 1000.0);
                }
                if (analysis != null) {
                    info.put("peak_db", round1(analysis.peakDb));
                    info.put("envelope_db", analysis.envelopeDb);
                    info.put("zcr_hz", analysis.zcrHz);
                    info.put("trajectory_seconds_per_point", analysis.secondsPerPoint);
                    if (analysis.loopPeriodSeconds != null) {
                        info.put("loop_period_seconds", analysis.loopPeriodSeconds);
                        info.put("loop_confidence", analysis.loopConfidence);
                    }
                    if (analysis.estimatedT60Seconds != null) {
                        info.put("estimated_t60_seconds", analysis.estimatedT60Seconds);
                    }
                }
            }
        } catch (Exception e) {
            info.put("format_error", String.valueOf(e.getMessage()));
        }
        return info;
    }

    private static boolean isDecodableFormat(int formatTag, Integer bitsPerSample) {
        if (bitsPerSample == null) {
            return false;
        }
        if (formatTag == 1) { // integer PCM
            return bitsPerSample == 8 || bitsPerSample == 16 || bitsPerSample == 24 || bitsPerSample == 32;
        }
        if (formatTag == 3) { // IEEE float
            return bitsPerSample == 32 || bitsPerSample == 64;
        }
        return false;
    }

    /** Temporal analysis results of a WAV data chunk. */
    private static final class WavAnalysis {
        double peakDb;
        List<Double> envelopeDb;
        List<Integer> zcrHz;
        double secondsPerPoint;
        Double loopPeriodSeconds;
        Double loopConfidence;
        Double estimatedT60Seconds;
    }

    /**
     * Stream-decode the data chunk (mixed to mono) and compute windowed RMS and
     * zero-crossing counts, then derive the trajectory, loop and decay descriptors.
     */
    private static WavAnalysis analyzeData(InputStream in, long dataSize, int formatTag,
            int channels, int sampleRate, int bitsPerSample, int blockAlign) throws IOException {
        long totalFrames = dataSize / blockAlign;
        if (totalFrames < 16) {
            skipFully(in, dataSize);
            return null;
        }
        long framesPerWindow = Math.max(1, totalFrames / ANALYSIS_WINDOWS);
        int windowCount = (int) ((totalFrames + framesPerWindow - 1) / framesPerWindow);

        double[] sumSquares = new double[windowCount];
        long[] frameCounts = new long[windowCount];
        int[] crossings = new int[windowCount];
        double peak = 0;
        int bytesPerSample = bitsPerSample / 8;

        byte[] buffer = new byte[Math.max(blockAlign, (1 << 16) / blockAlign * blockAlign)];
        long frameIndex = 0;
        double previousSample = 0;
        long remaining = dataSize;
        int carry = 0;
        while (remaining > 0) {
            int toRead = (int) Math.min(buffer.length - carry, remaining);
            int read = in.readNBytes(buffer, carry, toRead);
            if (read <= 0) {
                break;
            }
            int available = carry + read;
            int usable = available / blockAlign * blockAlign;
            for (int off = 0; off + blockAlign <= usable; off += blockAlign) {
                double mono = 0;
                for (int c = 0; c < channels; c++) {
                    mono += decodeSample(buffer, off + c * bytesPerSample, formatTag, bitsPerSample);
                }
                mono /= channels;
                int w = (int) (frameIndex / framesPerWindow);
                if (w >= windowCount) {
                    w = windowCount - 1;
                }
                sumSquares[w] += mono * mono;
                frameCounts[w]++;
                double abs = Math.abs(mono);
                if (abs > peak) {
                    peak = abs;
                }
                if ((previousSample < 0 && mono >= 0) || (previousSample >= 0 && mono < 0)) {
                    crossings[w]++;
                }
                previousSample = mono;
                frameIndex++;
            }
            carry = available - usable;
            if (carry > 0) {
                System.arraycopy(buffer, usable, buffer, 0, carry);
            }
            remaining -= read;
        }

        double windowSeconds = (double) framesPerWindow / sampleRate;
        double[] rms = new double[windowCount];
        double[] db = new double[windowCount];
        for (int i = 0; i < windowCount; i++) {
            rms[i] = frameCounts[i] > 0 ? Math.sqrt(sumSquares[i] / frameCounts[i]) : 0;
            db[i] = Math.max(SILENCE_FLOOR_DB, 20 * Math.log10(rms[i] + 1e-12));
        }

        WavAnalysis analysis = new WavAnalysis();
        analysis.peakDb = 20 * Math.log10(peak + 1e-12);
        int points = Math.min(TRAJECTORY_POINTS, windowCount);
        int per = windowCount / points;
        List<Double> envOut = new ArrayList<>(points);
        List<Integer> zcrOut = new ArrayList<>(points);
        for (int i = 0; i < points; i++) {
            double energy = 0;
            long frames = 0;
            long cross = 0;
            for (int j = i * per; j < Math.min((i + 1) * per, windowCount); j++) {
                energy += sumSquares[j];
                frames += frameCounts[j];
                cross += crossings[j];
            }
            double r = frames > 0 ? Math.sqrt(energy / frames) : 0;
            envOut.add(round1(Math.max(SILENCE_FLOOR_DB, 20 * Math.log10(r + 1e-12))));
            double seconds = frames / (double) sampleRate;
            // Half the zero-crossing rate approximates the dominant frequency.
            zcrOut.add(seconds > 0 ? (int) Math.round(cross / seconds / 2) : 0);
        }
        analysis.envelopeDb = envOut;
        analysis.zcrHz = zcrOut;
        analysis.secondsPerPoint = Math.round(per * windowSeconds * 1000.0) / 1000.0;

        detectLoop(analysis, rms, windowSeconds);
        if (analysis.loopPeriodSeconds == null) {
            estimateDecay(analysis, db, windowSeconds);
        }
        return analysis;
    }

    private static double decodeSample(byte[] buf, int off, int formatTag, int bits) {
        if (formatTag == 3) {
            if (bits == 32) {
                int v = (buf[off] & 0xFF) | (buf[off + 1] & 0xFF) << 8
                    | (buf[off + 2] & 0xFF) << 16 | (buf[off + 3] & 0xFF) << 24;
                return Float.intBitsToFloat(v);
            }
            long v = 0;
            for (int i = 7; i >= 0; i--) {
                v = (v << 8) | (buf[off + i] & 0xFFL);
            }
            return Double.longBitsToDouble(v);
        }
        switch (bits) {
            case 8: // unsigned
                return ((buf[off] & 0xFF) - 128) / 128.0;
            case 16:
                return ((short) ((buf[off] & 0xFF) | buf[off + 1] << 8)) / 32768.0;
            case 24: {
                int v = (buf[off] & 0xFF) | (buf[off + 1] & 0xFF) << 8 | buf[off + 2] << 16;
                return v / 8388608.0;
            }
            default: {
                int v = (buf[off] & 0xFF) | (buf[off + 1] & 0xFF) << 8
                    | (buf[off + 2] & 0xFF) << 16 | buf[off + 3] << 24;
                return v / 2147483648.0;
            }
        }
    }

    /**
     * Detect a repeating level pattern via autocorrelation of the mean-removed envelope.
     * Reports the shortest lag whose correlation comes close to the overall maximum, so
     * the fundamental period is preferred over its multiples.
     */
    private static void detectLoop(WavAnalysis analysis, double[] rms, double windowSeconds) {
        int n = rms.length;
        if (n < 16 || n * windowSeconds < 1.0) {
            return;
        }
        double mean = 0;
        for (double r : rms) {
            mean += r;
        }
        mean /= n;
        double variance = 0;
        for (double r : rms) {
            variance += (r - mean) * (r - mean);
        }
        if (mean <= 0 || Math.sqrt(variance / n) / mean < 0.05) {
            return; // essentially steady level: no meaningful period
        }
        double r0 = variance;
        double[] corr = new double[n / 2 + 1];
        for (int lag = 1; lag <= n / 2; lag++) {
            double sum = 0;
            for (int i = 0; i + lag < n; i++) {
                sum += (rms[i] - mean) * (rms[i + lag] - mean);
            }
            corr[lag] = sum / r0;
        }
        // A true period must first decorrelate and then come back: without the dip, high
        // correlation at small lags is just a trend (e.g. a decaying one-shot).
        int dipLag = -1;
        for (int lag = 1; lag <= n / 2; lag++) {
            if (corr[lag] < 0.3) {
                dipLag = lag;
                break;
            }
        }
        if (dipLag < 0) {
            return;
        }
        int bestLag = -1;
        double bestR = 0;
        for (int lag = Math.max(4, dipLag + 1); lag <= n / 2; lag++) {
            if (corr[lag] > bestR) {
                bestR = corr[lag];
                bestLag = lag;
            }
        }
        if (bestLag < 0 || bestR < 0.5) {
            return;
        }
        // Prefer the fundamental: the smallest local-maximum lag nearly as good as the best.
        int chosen = bestLag;
        for (int lag = Math.max(4, dipLag + 1); lag < bestLag; lag++) {
            boolean localMax = corr[lag] >= corr[lag - 1] && corr[lag] >= corr[Math.min(n / 2, lag + 1)];
            if (localMax && corr[lag] >= 0.8 * bestR) {
                chosen = lag;
                break;
            }
        }
        analysis.loopPeriodSeconds = Math.round(chosen * windowSeconds * 1000.0) / 1000.0;
        analysis.loopConfidence = Math.round(Math.min(1.0, corr[chosen]) * 100.0) / 100.0;
    }

    /**
     * Estimate a T60 decay time for one-shot material: linear fit of the dB envelope
     * from the peak window over its decaying span, extrapolated to -60 dB.
     */
    private static void estimateDecay(WavAnalysis analysis, double[] db, double windowSeconds) {
        int n = db.length;
        int peakIdx = 0;
        for (int i = 1; i < n; i++) {
            if (db[i] > db[peakIdx]) {
                peakIdx = i;
            }
        }
        if (peakIdx > n / 4) {
            return; // peak too late: not one-shot-like
        }
        // Decaying span: follow the envelope down until it stops falling or hits the floor.
        int end = peakIdx;
        double runningMin = db[peakIdx];
        for (int i = peakIdx + 1; i < n; i++) {
            if (db[i] <= SILENCE_FLOOR_DB + 3 || db[i] > runningMin + 6) {
                break;
            }
            runningMin = Math.min(runningMin, db[i]);
            end = i;
        }
        int count = end - peakIdx + 1;
        if (count < 3 || count * windowSeconds < 0.05) {
            return;
        }
        // Least-squares slope of dB over time.
        double sx = 0, sy = 0, sxx = 0, sxy = 0;
        for (int i = peakIdx; i <= end; i++) {
            double x = (i - peakIdx) * windowSeconds;
            sx += x;
            sy += db[i];
            sxx += x * x;
            sxy += x * db[i];
        }
        double slope = (count * sxy - sx * sy) / (count * sxx - sx * sx + 1e-12);
        if (slope >= -1.0) {
            return; // not meaningfully decaying
        }
        double t60 = 60.0 / -slope;
        if (t60 > 0.01 && t60 < 60) {
            analysis.estimatedT60Seconds = Math.round(t60 * 100.0) / 100.0;
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        long remaining = n;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    return;
                }
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    /**
     * Read a .multisample archive (a ZIP) and report its metadata and zone count.
     */
    static Map<String, Object> describeMultisample(Path file) throws IOException {
        Map<String, Object> info = describePlainFile(file);
        try (ZipFile zip = new ZipFile(file.toFile())) {
            int wavCount = 0;
            ZipEntry metaEntry = null;
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName().toLowerCase();
                if (name.endsWith(".wav")) {
                    wavCount++;
                } else if (name.endsWith("multisample.xml")) {
                    metaEntry = entry;
                }
            }
            info.put("zone_wav_count", wavCount);
            if (metaEntry != null) {
                String xml = new String(zip.getInputStream(metaEntry).readNBytes(64 * 1024));
                putXmlValue(info, "multisample_name", xml, "<multisample name=\"([^\"]*)\"");
                putXmlValue(info, "category", xml, "<category>([^<]*)</category>");
                putXmlValue(info, "creator", xml, "<creator>([^<]*)</creator>");
                putXmlValue(info, "description", xml, "<description>([^<]*)</description>");
                Matcher zones = Pattern.compile("<sample ").matcher(xml);
                int zoneCount = 0;
                while (zones.find()) {
                    zoneCount++;
                }
                info.put("zone_count", zoneCount);
            }
        } catch (Exception e) {
            info.put("format_error", String.valueOf(e.getMessage()));
        }
        return info;
    }

    private static void putXmlValue(Map<String, Object> info, String key, String xml, String regex) {
        Matcher m = Pattern.compile(regex).matcher(xml);
        if (m.find() && !m.group(1).isEmpty()) {
            info.put(key, m.group(1));
        }
    }
}
