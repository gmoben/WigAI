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

    /**
     * Read a WAV file's fmt chunk and data size to report its audio format and duration.
     */
    static Map<String, Object> describeWav(Path file) throws IOException {
        Map<String, Object> info = describePlainFile(file);
        try (InputStream in = Files.newInputStream(file)) {
            byte[] header = in.readNBytes(12);
            if (header.length < 12
                    || !"RIFF".equals(new String(header, 0, 4))
                    || !"WAVE".equals(new String(header, 8, 4))) {
                info.put("format", "not-riff-wave");
                return info;
            }
            Integer channels = null;
            Integer sampleRate = null;
            Integer bitsPerSample = null;
            Integer byteRate = null;
            Long dataSize = null;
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
                        b.getShort(); // audio format tag
                        channels = (int) b.getShort();
                        sampleRate = b.getInt();
                        byteRate = b.getInt();
                        b.getShort(); // block align
                        bitsPerSample = (int) b.getShort();
                    }
                    skipFully(in, chunkSize - Math.min(chunkSize, 64) + (chunkSize % 2));
                } else if ("data".equals(chunkId)) {
                    dataSize = chunkSize;
                    skipFully(in, chunkSize + (chunkSize % 2));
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
            }
        } catch (Exception e) {
            info.put("format_error", String.valueOf(e.getMessage()));
        }
        return info;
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
