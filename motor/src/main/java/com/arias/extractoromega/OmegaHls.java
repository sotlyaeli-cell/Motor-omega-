package com.arias.extractoromega;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cliente HLS mínimo propio de extractorOMEGA (2026-12-29).
 *
 * HLS no es extracción: es un mecanismo de entrega estándar
 * (manifiesto .m3u8 + segmentos). Este cliente parsea el manifiesto
 * maestro, elige la rendición de audio puro (itag 234 calidad,
 * 233 ahorro cuando el manifiesto las trae), baja la lista de
 * segmentos y los cose en orden a un archivo, validando cada
 * segmento y la integridad total. Reanuda por segmento: el .part
 * guarda cuántos segmentos lleva en un .hlsmeta y la siguiente
 * corrida continúa en el segmento que falta, sin re-pedir los ya
 * bajados. Cancelable entre segmentos.
 *
 * Sin código de terceros: parser propio de las líneas que usamos
 * (EXT-X-MEDIA, EXT-X-STREAM-INF, EXT-X-MAP, EXTINF, ENDLIST).
 * No salta anti-bot: un HTTP 403/429 se reporta tal cual y para.
 */
public final class OmegaHls {

    /** GET de texto inyectable para pruebas sin red. */
    public interface TextFetcher { String get(String url, String userAgent) throws Exception; }
    /** GET de bytes inyectable para pruebas sin red. */
    public interface ByteFetcher { byte[] get(String url, String userAgent) throws Exception; }

    public static final class Rendition {
        public String uri = "";
        public long bandwidth;
        public String codecs = "";
        public String resolution = "";
        public String name = "";
        public boolean audioOnly;
        public int itag;
        @Override public String toString() {
            return (audioOnly ? "audio" : "mux") + " itag=" + itag
                    + " bw=" + bandwidth + " " + codecs + " " + resolution;
        }
    }

    public static final class Segment {
        public String uri = "";
        public double durationSec;
        public boolean init;
    }

    public static final class MediaPlaylist {
        public final List<Segment> segments = new ArrayList<>();
        public double totalDurationSec;
        public boolean ended;
        public boolean live() { return !ended; }
    }

    public static final class Result {
        public File file;
        public long bytes;
        public int segments;
        public int segmentsDone;
        public int itag;
        public long bitrate;
        public double durationSec;
        public boolean complete;
        public boolean cancelled;
        public boolean resumed;
        public boolean integrityOk;
    }

    private static final int MAX_MANIFEST_BYTES = 2_000_000;
    private static final int MAX_SEGMENT_BYTES = 32_000_000;
    private static final Pattern ITAG_IN_URI = Pattern.compile("/itag/(\\d+)/");
    private static final Pattern ITAG_EQ = Pattern.compile("[?&]itag=(\\d+)");

    private final TextFetcher textFetcher;
    private final ByteFetcher byteFetcher;

    public OmegaHls() { this(null, null); }

    public OmegaHls(TextFetcher textFetcher, ByteFetcher byteFetcher) {
        this.textFetcher = textFetcher != null ? textFetcher : new TextFetcher() {
            public String get(String url, String ua) throws Exception {
                return httpGetText(url, ua);
            }
        };
        this.byteFetcher = byteFetcher != null ? byteFetcher : new ByteFetcher() {
            public byte[] get(String url, String ua) throws Exception {
                return httpGetBytes(url, ua);
            }
        };
    }

    // ---------- parseo ----------

    /** Resuelve una URI del manifiesto contra la URL del manifiesto. */
    public static String resolveUri(String base, String uri) {
        if (uri == null) return null;
        uri = uri.trim();
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri;
        try { return new URL(new URL(base), uri).toString(); }
        catch (Exception e) { return uri; }
    }

    private static String attr(String line, String key) {
        Matcher m = Pattern.compile(key + "=\"([^\"]*)\"").matcher(line);
        if (m.find()) return m.group(1);
        m = Pattern.compile(key + "=([^,\\s]+)").matcher(line);
        return m.find() ? m.group(1) : null;
    }

    private static int itagOf(String uri, String name) {
        if (uri != null) {
            Matcher m = ITAG_IN_URI.matcher(uri);
            if (m.find()) return Integer.parseInt(m.group(1));
            m = ITAG_EQ.matcher(uri);
            if (m.find()) return Integer.parseInt(m.group(1));
        }
        if (name != null && name.matches(".*\\b(233|234)\\b.*"))
            return name.contains("234") ? 234 : 233;
        return 0;
    }

    /** Parsea el manifiesto maestro: rendiciones de audio y muxadas. */
    public static List<Rendition> parseMaster(String text, String baseUrl) {
        List<Rendition> out = new ArrayList<>();
        if (text == null) return out;
        String[] lines = text.split("\\r?\\n");
        Rendition pending = null;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-MEDIA:")) {
                String type = attr(line, "TYPE");
                String uri = attr(line, "URI");
                if (uri == null) continue;
                Rendition r = new Rendition();
                r.uri = resolveUri(baseUrl, uri);
                r.audioOnly = "AUDIO".equalsIgnoreCase(type == null ? "" : type);
                String name = attr(line, "NAME");
                r.name = name == null ? "" : name;
                String bw = attr(line, "BANDWIDTH");
                if (bw != null) try { r.bandwidth = Long.parseLong(bw); }
                        catch (Exception ignored) { }
                r.itag = itagOf(r.uri, r.name);
                out.add(r);
                pending = null;
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pending = new Rendition();
                String bw = attr(line, "BANDWIDTH");
                if (bw != null) try { pending.bandwidth = Long.parseLong(bw); }
                        catch (Exception ignored) { }
                String codecs = attr(line, "CODECS");
                pending.codecs = codecs == null ? "" : codecs;
                String res = attr(line, "RESOLUTION");
                pending.resolution = res == null ? "" : res;
                // Audio puro también puede venir como STREAM-INF sin video.
                pending.audioOnly = pending.resolution.isEmpty()
                        && !pending.codecs.toLowerCase().contains("avc")
                        && !pending.codecs.toLowerCase().contains("vp9")
                        && !pending.codecs.toLowerCase().contains("av01");
            } else if (!line.startsWith("#") && pending != null) {
                pending.uri = resolveUri(baseUrl, line);
                pending.itag = itagOf(pending.uri, pending.name);
                out.add(pending);
                pending = null;
            }
        }
        return out;
    }

    /**
     * Elige rendición de audio: calidad = itag 234 si está, si no la de
     * audio puro con más ancho de banda; ahorro = itag 233 o la menor.
     * Sin audio puro devuelve null (no fingimos con una muxada).
     */
    public static Rendition chooseAudio(List<Rendition> renditions, boolean saver) {
        if (renditions == null) return null;
        Rendition best = null;
        for (Rendition r : renditions) {
            if (!r.audioOnly || r.uri == null || r.uri.isEmpty()) continue;
            if (saver && r.itag == 233) return r;
            if (!saver && r.itag == 234) return r;
            if (best == null) { best = r; continue; }
            long bwR = r.bandwidth > 0 ? r.bandwidth
                    : (r.itag == 234 ? 131_000 : r.itag == 233 ? 49_000 : 0);
            long bwB = best.bandwidth > 0 ? best.bandwidth
                    : (best.itag == 234 ? 131_000 : best.itag == 233 ? 49_000 : 0);
            if (saver ? bwR < bwB : bwR > bwB) best = r;
        }
        return best;
    }

    /** Parsea la lista de segmentos (media playlist). */
    public static MediaPlaylist parseMedia(String text, String baseUrl) {
        MediaPlaylist mp = new MediaPlaylist();
        if (text == null) return mp;
        double pendingDur = 0;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-MAP:")) {
                String uri = attr(line, "URI");
                if (uri != null) {
                    Segment s = new Segment();
                    s.uri = resolveUri(baseUrl, uri);
                    s.init = true;
                    mp.segments.add(s);
                }
            } else if (line.startsWith("#EXTINF:")) {
                String v = line.substring("#EXTINF:".length());
                int comma = v.indexOf(',');
                if (comma >= 0) v = v.substring(0, comma);
                try { pendingDur = Double.parseDouble(v.trim()); }
                catch (Exception ignored) { pendingDur = 0; }
            } else if (line.startsWith("#EXT-X-ENDLIST")) {
                mp.ended = true;
            } else if (!line.startsWith("#")) {
                Segment s = new Segment();
                s.uri = resolveUri(baseUrl, line);
                s.durationSec = pendingDur;
                mp.segments.add(s);
                mp.totalDurationSec += pendingDur;
                pendingDur = 0;
            }
        }
        return mp;
    }

    // ---------- descarga cosiendo segmentos ----------

    /**
     * Baja el audio HLS completo a dest cosiendo segmentos en orden.
     * Reanuda por segmento si el .part y su .hlsmeta cuadran con la
     * lista actual (mismo número de segmentos y bytes registrados).
     */
    public Result download(String masterUrl, File dest, boolean saver,
                           OmegaDownloader.Progress progress,
                           OmegaDownloader.CancelToken token,
                           String userAgent) throws Exception {
        if (masterUrl == null || masterUrl.isEmpty())
            throw new IllegalStateException("HLS sin manifiesto");
        if (dest.getParentFile() != null) dest.getParentFile().mkdirs();
        String master = textFetcher.get(masterUrl, userAgent);
        List<Rendition> renditions = parseMaster(master, masterUrl);
        Rendition audio = chooseAudio(renditions, saver);
        if (audio == null)
            throw new IllegalStateException("HLS sin rendición de audio puro ("
                    + renditions.size() + " rendiciones en el manifiesto)");
        String mediaText = textFetcher.get(audio.uri, userAgent);
        MediaPlaylist media = parseMedia(mediaText, audio.uri);
        if (media.segments.isEmpty())
            throw new IllegalStateException("HLS sin segmentos");
        if (!media.ended)
            throw new IllegalStateException("HLS en vivo: no se cose a archivo; "
                    + "se reproduce como manifiesto");

        Result r = new Result();
        r.itag = audio.itag;
        r.bitrate = audio.bandwidth > 0 ? audio.bandwidth
                : (audio.itag == 234 ? 131_000 : audio.itag == 233 ? 49_000 : 0);
        r.durationSec = media.totalDurationSec;
        r.segments = media.segments.size();
        long estimatedTotal = r.bitrate > 0 && media.totalDurationSec > 0
                ? (long) (r.bitrate / 8.0 * media.totalDurationSec) : -1;

        File part = new File(dest.getParentFile(), dest.getName() + ".part");
        File meta = new File(part.getPath() + ".hlsmeta");
        int startSegment = 0;
        long existing = 0;
        long[] saved = readHlsMeta(meta);
        if (part.exists() && saved != null
                && saved[0] == media.segments.size()
                && saved[2] == audio.itag
                && part.length() == saved[3] && saved[1] > 0
                && saved[1] < media.segments.size()) {
            startSegment = (int) saved[1];
            existing = part.length();
            r.resumed = true;
        } else if (part.exists()) {
            part.delete();
        }
        r.segmentsDone = startSegment;
        r.bytes = existing;
        if (progress != null) progress.onProgress(existing, estimatedTotal);

        boolean cancelled = false;
        try (FileOutputStream out = new FileOutputStream(part, existing > 0)) {
            for (int i = startSegment; i < media.segments.size(); i++) {
                if (token != null && token.cancelled()) { cancelled = true; break; }
                Segment seg = media.segments.get(i);
                byte[] data = byteFetcher.get(seg.uri, userAgent);
                if (data == null || data.length == 0)
                    throw new IllegalStateException("HLS segmento " + (i + 1)
                            + "/" + media.segments.size() + " vacío (integridad)");
                if (data.length > MAX_SEGMENT_BYTES)
                    throw new IllegalStateException("HLS segmento demasiado grande");
                out.write(data);
                out.flush();
                existing += data.length;
                r.segmentsDone = i + 1;
                r.bytes = existing;
                writeHlsMeta(meta, media.segments.size(), i + 1, audio.itag, existing);
                if (progress != null) progress.onProgress(existing, estimatedTotal);
            }
        }
        r.cancelled = cancelled;
        r.complete = !cancelled && r.segmentsDone == media.segments.size();
        r.integrityOk = r.complete && integrityOk(existing, estimatedTotal);
        if (r.complete && !r.integrityOk)
            throw new IllegalStateException("HLS integridad: " + existing
                    + " bytes no cuadran con lo estimado (" + estimatedTotal + ")");
        if (r.complete) {
            if (dest.exists()) dest.delete();
            if (!part.renameTo(dest))
                throw new IllegalStateException("No se pudo finalizar la descarga HLS");
            meta.delete();
            r.file = dest;
        } else {
            r.file = part;
        }
        return r;
    }

    /** Integridad total: bytes dentro de una banda amplia de lo estimado. */
    public static boolean integrityOk(long bytes, long estimatedTotal) {
        if (bytes <= 0) return false;
        if (estimatedTotal <= 0) return true; // sin estimación no se finge
        double ratio = (double) bytes / (double) estimatedTotal;
        return ratio >= 0.45 && ratio <= 1.8;
    }

    // meta: segmentosTotal \n segmentosHechos \n itag \n bytes
    private static long[] readHlsMeta(File meta) {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new FileInputStream(meta), StandardCharsets.UTF_8))) {
            long[] out = new long[4];
            for (int i = 0; i < 4; i++) out[i] = Long.parseLong(in.readLine().trim());
            return out;
        } catch (Exception e) { return null; }
    }

    private static void writeHlsMeta(File meta, int total, int done,
                                     int itag, long bytes) throws java.io.IOException {
        try (OutputStream out = new FileOutputStream(meta)) {
            out.write((total + "\n" + done + "\n" + itag + "\n" + bytes + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
    }

    // ---------- HTTP por defecto ----------

    private static HttpURLConnection open(String url, String userAgent) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(30000);
        if (userAgent != null && !userAgent.isEmpty())
            c.setRequestProperty("User-Agent", userAgent);
        return c;
    }

    public static String httpGetText(String url, String userAgent) throws Exception {
        byte[] data = httpGetBytesLimited(url, userAgent, MAX_MANIFEST_BYTES);
        return new String(data, StandardCharsets.UTF_8);
    }

    public static byte[] httpGetBytes(String url, String userAgent) throws Exception {
        return httpGetBytesLimited(url, userAgent, MAX_SEGMENT_BYTES);
    }

    private static byte[] httpGetBytesLimited(String url, String userAgent,
                                              int maxBytes) throws Exception {
        HttpURLConnection c = open(url, userAgent);
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300)
                throw new OmegaExtractor.HttpException(code,
                        OmegaExtractor.parseRetryAfter(c.getHeaderField("Retry-After")));
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > maxBytes)
                        throw new IllegalStateException("HLS respuesta demasiado grande");
                }
                return bos.toByteArray();
            }
        } finally { c.disconnect(); }
    }
}
