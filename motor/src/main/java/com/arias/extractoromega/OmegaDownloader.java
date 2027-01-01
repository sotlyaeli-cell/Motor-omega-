package com.arias.extractoromega;

import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Descargas reanudables: baja a un archivo .part con petición por rangos;
 * si se interrumpe, la siguiente vez continúa donde iba. Al completar,
 * renombra y guarda los datos de la canción (y su portada) junto al audio
 * para reproducir sin red.
 *
 * Cancelación: con un CancelToken la descarga para limpio entre trozos
 * (y entre lecturas dentro de un trozo), deja el .part reanudable y
 * devuelve Result.cancelled=true, complete=false. Ojo: si el servidor se
 * queda colgado sin mandar datos, la cancelación se nota al vencer el
 * readTimeout (30 s) o al llegar el siguiente dato, no al instante.
 */
public final class OmegaDownloader {

    public interface Progress { void onProgress(long done, long total); }

    // Diagnóstico visible de la última descarga (Alfa 0.8).
    public static volatile String lastStrategy = "";
    public static volatile String lastTramos = "";
    public static volatile String lastFailure = "";
    public static volatile long lastBytes = 0;
    public static volatile long lastMs = 0;
    // Alfa 0.9: en qué petición cortó, con cuántos bytes y de qué tipo.
    public static volatile int lastRequests = 0;
    /** Peticiones al enlace firmado en la canción actual (Alfa 1.0). */
    public static volatile int songRequests = 0;
    public static void resetSongRequests() { songRequests = 0; }
    public static volatile long lastCutBytes = 0;
    public static volatile String lastFailureKind = "";

    private static HttpURLConnection openRange(String url, long from, long want,
            String userAgent, boolean rangeParam) throws Exception {
        String u = rangeParam ? url + (url.contains("?") ? "&" : "?")
                + "range=" + from + "-" + (from + want - 1) : url;
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent",
                userAgent != null && !userAgent.isEmpty() ? userAgent
                : "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip");
        if (!rangeParam)
            c.setRequestProperty("Range", "bytes=" + from + "-" + (from + want - 1));
        return c;
    }

    /** Señal de cancelación cooperativa; se consulta entre trozos. */
    public interface CancelToken { boolean cancelled(); }

    /** CancelToken simple: otro hilo llama cancel() y la descarga para. */
    public static final class SimpleCancelToken implements CancelToken {
        private volatile boolean cancelled;
        public void cancel() { cancelled = true; }
        public boolean cancelled() { return cancelled; }
    }

    public static final class Result {
        public File file;
        public long bytes;
        public boolean resumed;
        public boolean complete;
        public boolean cancelled;
    }

    /**
     * Descarga url a dest. maxBytesThisRun > 0 limita esta corrida
     * (sirve para probar la reanudación y para pausar).
     */
    public static Result download(String url, File dest, long maxBytesThisRun,
                                  Progress progress) throws Exception {
        return download(url, dest, maxBytesThisRun, progress, null, null);
    }

    /** Igual, pero abriendo el enlace con la identidad del cliente que lo resolvió. */
    public static Result download(String url, File dest, long maxBytesThisRun,
                                  Progress progress, String userAgent) throws Exception {
        return download(url, dest, maxBytesThisRun, progress, userAgent, null);
    }

    /** Igual, cancelable: al cancelar deja el .part listo para reanudar. */
    public static Result download(String url, File dest, long maxBytesThisRun,
                                  Progress progress, CancelToken token) throws Exception {
        return download(url, dest, maxBytesThisRun, progress, null, token);
    }

    public static Result download(String url, File dest, long maxBytesThisRun,
                                  Progress progress, String userAgent,
                                  CancelToken token) throws Exception {
        return download(url, dest, maxBytesThisRun, progress, userAgent, token, 0);
    }

    /** Igual, con el tamaño total conocido (clen) para pedir el rango exacto. */
    public static Result download(String url, File dest, long maxBytesThisRun,
                                  Progress progress, String userAgent,
                                  CancelToken token, long expectedTotal)
            throws Exception {
        return download(url, dest, maxBytesThisRun, progress, userAgent,
                token, expectedTotal, false);
    }

    /**
     * Igual, con una sola petición al enlace si singleRequest: sin
     * reintento con rango por parámetro ni continuaciones. En el
     * teléfono el enlace firmado de WEB_REMIX responde 403 a la
     * segunda petición aunque la primera haya entregado; el camino
     * feliz debe tocar el enlace exactamente una vez.
     */
    public static Result download(String url, File dest, long maxBytesThisRun,
                                  Progress progress, String userAgent,
                                  CancelToken token, long expectedTotal,
                                  boolean singleRequest)
            throws Exception {
        File part = new File(dest.getParentFile(), dest.getName() + ".part");
        if (dest.getParentFile() != null) dest.getParentFile().mkdirs();
        long existing = part.exists() ? part.length() : 0;
        Result r = new Result();
        r.resumed = existing > 0;
        if (token != null && token.cancelled()) {
            r.file = part;
            r.bytes = existing;
            r.cancelled = true;
            return r;
        }
        long total = -1;
        // Un .part solo se reanuda si consta que es del mismo archivo remoto.
        File meta = new File(part.getPath() + ".meta");
        String identity = identityOf(url);
        String[] saved = readPartMeta(meta);
        if (existing > 0) {
            if (saved != null && saved[0].equals(identity)) {
                total = Long.parseLong(saved[1]);
            }
            if (saved == null || !saved[0].equals(identity)
                    || (total > 0 && existing > total)) {
                part.delete();
                existing = 0;
                total = -1;
                r.resumed = false;
            }
        }
        if (expectedTotal > 0) total = expectedTotal;
        writePartMeta(meta, identity, total);
        long thisRun = 0;
        boolean cancelled = false;
        // Alfa 0.8 (ruta única WEB_REMIX): rango ÚNICO de principio a fin
        // en una sola petición, como la medición que bajó 3 MB. Los
        // trozos de 1 MB obligaban a una segunda petición empezando en
        // el byte 1.000.000 y en la red del teléfono eso cortaba con
        // HTTP 403. Si una continuación (reanudación) corta igual, se
        // reintenta una vez con el rango como parámetro de la URL.
        final long CHUNK = 64_000_000L;
        lastStrategy = singleRequest
                ? "una sola petición al enlace firmado, sin sonda ni reintentos internos"
                : "rango único exacto en una petición, sin sonda previa";
        lastTramos = "";
        lastFailure = "";
        lastRequests = 0;
        lastCutBytes = 0;
        lastFailureKind = "";
        long dlStart = System.currentTimeMillis();
        try (FileOutputStream out = new FileOutputStream(part, existing > 0)) {
            while (true) {
                if (total > 0 && existing >= total) break;
                if (token != null && token.cancelled()) { cancelled = true; break; }
                if (maxBytesThisRun > 0 && thisRun >= maxBytesThisRun) break;
                long want = CHUNK;
                if (total > 0) want = Math.min(want, total - existing);
                if (maxBytesThisRun > 0) want = Math.min(want, maxBytesThisRun - thisRun);
                if (singleRequest && lastRequests >= 1) break; // incompleta: no tocar el enlace otra vez
                boolean rangeParam = false;
                lastRequests++; songRequests++;
                HttpURLConnection c = openRange(url, existing, want, userAgent, false);
                int code = c.getResponseCode();
                if (code == 403 && !singleRequest) {
                    // Alfa 0.9: reintento con el rango como parámetro
                    // también al empezar (antes solo al continuar).
                    lastRequests++; songRequests++;
                    c.disconnect();
                    rangeParam = true;
                    c = openRange(url, existing, want, userAgent, true);
                    code = c.getResponseCode();
                    if (code == 200 || code == 206)
                        lastStrategy = "rango único + continuación por parámetro range";
                }
                if (code == 416) {
                    c.disconnect();
                    if (total > 0 && existing >= total) break; // ya está completo
                    if (existing == 0) throw new IllegalStateException("Descarga HTTP 416");
                    out.getChannel().truncate(0); // no cuadra: empezar limpio
                    existing = 0; total = -1; r.resumed = false;
                    continue;
                }
                if (code != 206 && code != 200) {
                    c.disconnect();
                    lastFailure = "Descarga HTTP " + code + (existing > 0
                            ? " al continuar en " + existing + " bytes" : " al empezar")
                            + " (petición " + lastRequests + ")";
                    lastFailureKind = code == 403 ? "403 del servidor"
                            : "HTTP " + code + " del servidor";
                    lastCutBytes = existing;
                    lastBytes = existing;
                    lastMs = Math.max(1, System.currentTimeMillis() - dlStart);
                    throw new IllegalStateException(lastFailure);
                }
                if (code == 200 && existing > 0 && !rangeParam) {
                    // El servidor ignoró el rango y manda todo: reiniciar limpio.
                    out.getChannel().truncate(0);
                    existing = 0;
                }
                String contentRange = c.getHeaderField("Content-Range");
                long start = -1, size = -1;
                if (contentRange != null && contentRange.contains("/")) {
                    try {
                        size = Long.parseLong(contentRange.substring(
                                contentRange.lastIndexOf('/') + 1).trim());
                    } catch (Exception ignored) { }
                    try {
                        start = Long.parseLong(contentRange.substring(
                                contentRange.indexOf(' ') + 1,
                                contentRange.indexOf('-')).trim());
                    } catch (Exception ignored) { }
                }
                if (code == 206 && existing > 0 && (start >= 0 && start != existing
                        || size > 0 && total > 0 && size != total)) {
                    c.disconnect(); // el remoto cambió: empezar limpio
                    out.getChannel().truncate(0);
                    existing = 0; total = -1; r.resumed = false;
                    continue;
                }
                if (size > 0) total = size;
                if (total < 0 && code == 200) total = c.getContentLengthLong();
                writePartMeta(meta, identity, total);
                long chunkRead = 0;
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[32768];
                    int n;
                    long lastProgress = 0;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        chunkRead += n;
                        if (progress != null && chunkRead - lastProgress >= 262144) {
                            lastProgress = chunkRead;
                            progress.onProgress(existing + chunkRead, total);
                        }
                        if (token != null && token.cancelled()) { cancelled = true; break; }
                    }
                } catch (java.io.IOException ioe) {
                    lastFailureKind = "corte de red";
                    lastCutBytes = existing + chunkRead;
                    lastFailure = "corte de red con " + lastCutBytes
                            + " bytes (petición " + lastRequests + "): "
                            + ioe.getMessage();
                    lastBytes = lastCutBytes;
                    lastMs = Math.max(1, System.currentTimeMillis() - dlStart);
                    throw ioe;
                } finally { c.disconnect(); }
                lastTramos += (lastTramos.isEmpty() ? "" : " + ")
                        + (chunkRead / 1024) + " KB";
                existing += chunkRead;
                thisRun += chunkRead;
                if (progress != null) progress.onProgress(existing, total);
                if (cancelled) break;
                if (chunkRead == 0) break;
                if (total > 0 && existing >= total) break;
                if (code == 200 && !rangeParam) break; // entregó todo de una vez
            }
            out.flush();
        }
        r.bytes = existing;
        lastBytes = existing;
        lastMs = Math.max(1, System.currentTimeMillis() - dlStart);
        r.cancelled = cancelled;
        r.complete = !cancelled && total > 0 && existing >= total;
        if (r.complete) {
            if (dest.exists()) dest.delete();
            if (!part.renameTo(dest))
                throw new IllegalStateException("No se pudo finalizar la descarga");
            meta.delete();
            r.file = dest;
        } else {
            r.file = part;
        }
        return r;
    }

    /** id+itag+clen+lmt en googlevideo (la URL cambia al renovarse); si no, la URL. */
    private static String identityOf(String url) {
        StringBuilder id = new StringBuilder();
        boolean itag = false;
        int q = url.indexOf('?');
        if (q >= 0) for (String p : url.substring(q + 1).split("&")) {
            if (p.startsWith("itag=")) itag = true;
            if (p.startsWith("id=") || p.startsWith("itag=")
                    || p.startsWith("clen=") || p.startsWith("lmt="))
                id.append(p).append('&');
        }
        return itag ? id.toString() : url;
    }

    private static String[] readPartMeta(File meta) {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new FileInputStream(meta), StandardCharsets.UTF_8))) {
            String identity = in.readLine(), total = in.readLine();
            Long.parseLong(total);
            return new String[] { identity, total };
        } catch (Exception e) { return null; }
    }

    private static void writePartMeta(File meta, String identity, long total)
            throws java.io.IOException {
        try (OutputStream out = new FileOutputStream(meta)) {
            out.write((identity + "\n" + total + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Descarga HLS cosiendo segmentos (ver OmegaHls). */
    public static Result downloadHls(String masterUrl, File dest, boolean saver,
                                     Progress progress, String userAgent,
                                     CancelToken token) throws Exception {
        OmegaHls.Result hr = new OmegaHls().download(masterUrl, dest, saver,
                progress, token, userAgent);
        Result r = new Result();
        r.file = hr.file; r.bytes = hr.bytes; r.complete = hr.complete;
        r.cancelled = hr.cancelled; r.resumed = hr.resumed;
        return r;
    }

    // ---------- descarga de una colección (lista/álbum/favoritos) ----------

    /** Enlace ya resuelto para descargar, inyectable para probar sin red real. */
    public static final class AudioUrl {
        public String url;
        public String userAgent = "";
        public String mime;
        public long bitrate;
        /** Manifiesto HLS de respaldo (OMEGA ROUTER), o "". */
        public String hlsManifestUrl = "";
        public String mechanism = "CLASSIC";

        public AudioUrl() { }

        public AudioUrl(String url, String userAgent, String mime, long bitrate) {
            this.url = url;
            this.userAgent = userAgent == null ? "" : userAgent;
            this.mime = mime;
            this.bitrate = bitrate;
        }

        public static AudioUrl from(OmegaExtractor.Audio audio) {
            if (audio == null) return null;
            AudioUrl u = new AudioUrl(audio.url, audio.userAgent,
                    audio.mime, audio.bitrate);
            u.hlsManifestUrl = audio.hlsManifestUrl == null
                    ? "" : audio.hlsManifestUrl;
            u.mechanism = audio.mechanism == null ? "CLASSIC" : audio.mechanism;
            return u;
        }
    }

    /** Resuelve el enlace de descarga de cada canción (p. ej. con OmegaExtractor). */
    public interface UrlResolver {
        AudioUrl resolve(OmegaExtractor.Item item) throws Exception;
    }

    /**
     * Avance por canción: index es 0-based, done/totalBytes son los bytes de
     * esa canción (totalBytes -1 si el servidor no lo dijo). Se llama al
     * empezar cada canción y con cada trozo descargado.
     */
    public interface CollectionProgress {
        void onItem(int index, int total, OmegaExtractor.Item item, long done, long totalBytes);
    }

    public static final class CollectionResult {
        public int ok;
        public int failed;
        public boolean cancelled;
        /** Un mensaje por fallo (y avisos de metadata si el audio sí bajó). */
        public final List<String> errors = new ArrayList<>();
        /** Archivos completados (o que ya estaban descargados), en orden. */
        public final List<File> files = new ArrayList<>();
    }

    public static CollectionResult downloadCollection(List<OmegaExtractor.Item> items,
                                                      File dir, UrlResolver resolver)
            throws Exception {
        return downloadCollection(items, dir, resolver, null, null);
    }

    /**
     * Baja la lista en orden a dir, saltando los fallos sin detenerse: cada
     * canción que resuelve y baja completa guarda su metadata junto al audio.
     * Si el archivo destino ya existe (descarga previa), cuenta como ok sin
     * volver a bajar. Al cancelar, la canción en curso deja su .part
     * reanudable, las restantes no se intentan y cancelled=true (la cancelada
     * no cuenta como fallo).
     */
    public static CollectionResult downloadCollection(List<OmegaExtractor.Item> items,
                                                      File dir, final UrlResolver resolver,
                                                      final CollectionProgress progress,
                                                      CancelToken token) {
        CollectionResult result = new CollectionResult();
        if (items == null) return result;
        if (dir != null) dir.mkdirs();
        int total = items.size();
        for (int i = 0; i < total; i++) {
            OmegaExtractor.Item item = items.get(i);
            if (token != null && token.cancelled()) { result.cancelled = true; break; }
            if (item == null || !item.playable()) {
                result.failed++;
                result.errors.add("Elemento " + (i + 1) + ": no es reproducible");
                continue;
            }
            final int index = i;
            if (progress != null) progress.onItem(index, total, item, 0, -1);
            try {
                AudioUrl audio = resolver.resolve(item);
                if (audio == null || audio.url == null || audio.url.isEmpty())
                    throw new IllegalStateException("sin enlace de descarga");
                File dest = new File(dir, fileNameFor(item, audio.mime));
                if (dest.exists() && dest.length() > 0) {
                    result.ok++;
                    result.files.add(dest);
                    if (progress != null)
                        progress.onItem(index, total, item, dest.length(), dest.length());
                    continue;
                }
                Progress itemProgress = new Progress() {
                    public void onProgress(long done, long totalBytes) {
                        if (progress != null)
                            progress.onItem(index, total, item, done, totalBytes);
                    }
                };
                Result r;
                boolean hasHls = audio.hlsManifestUrl != null
                        && !audio.hlsManifestUrl.isEmpty();
                if (hasHls && "HLS".equals(audio.mechanism)) {
                    r = downloadHls(audio.hlsManifestUrl, dest, false,
                            itemProgress, audio.userAgent, token);
                } else {
                    try {
                        r = download(audio.url, dest, 0, itemProgress,
                                audio.userAgent, token);
                        if (!r.complete && !r.cancelled && hasHls)
                            throw new IllegalStateException(
                                    "clásica incompleta, respaldo HLS");
                    } catch (Exception classicError) {
                        if (!hasHls || (token != null && token.cancelled()))
                            throw classicError;
                        File part = new File(dir, dest.getName() + ".part");
                        if (part.exists()) part.delete();
                        r = downloadHls(audio.hlsManifestUrl, dest, false,
                                itemProgress, audio.userAgent, token);
                    }
                }
                if (r.cancelled) { result.cancelled = true; break; }
                if (!r.complete)
                    throw new IllegalStateException("descarga incompleta ("
                            + r.bytes + " bytes, quedó reanudable)");
                result.ok++;
                result.files.add(dest);
                try {
                    saveMetadata(dest, item, audio.mime, audio.bitrate);
                } catch (Exception e) {
                    result.errors.add(label(item) + ": bajó, pero no se guardó la metadata ("
                            + e.getMessage() + ")");
                }
            } catch (Exception e) {
                if (token != null && token.cancelled()) { result.cancelled = true; break; }
                result.failed++;
                result.errors.add(label(item) + ": " + e.getMessage());
            }
        }
        return result;
    }

    private static String label(OmegaExtractor.Item item) {
        return item.title != null && !item.title.isEmpty() ? item.title : item.id;
    }

    // ---------- espacio en disco ----------

    /** Tamaño total en bytes de un archivo o directorio (recursivo). 0 si no existe. */
    public static long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long sum = 0;
        Set<String> visited = new HashSet<>();
        List<File> stack = new ArrayList<>();
        stack.add(f);
        while (!stack.isEmpty()) {
            File cur = stack.remove(stack.size() - 1);
            File[] children = cur.listFiles();
            if (children == null) continue;
            for (File child : children) {
                if (child.isDirectory()) {
                    // No seguir ciclos de enlaces simbólicos.
                    try {
                        if (visited.add(child.getCanonicalPath())) stack.add(child);
                    } catch (Exception ignored) { }
                } else if (child.isFile()) {
                    sum += child.length();
                }
            }
        }
        return sum;
    }

    /**
     * Borra los archivos dentro de dir (recursivo, sin borrar dir) y devuelve
     * cuántos archivos borró. Con keepPartials=true conserva los .part para
     * poder reanudar. Nunca sale de dir: enlaces que apuntan fuera se dejan
     * intactos. Los subdirectorios que queden vacíos se eliminan.
     */
    public static int clearDir(File dir, boolean keepPartials) {
        if (dir == null || !dir.isDirectory()) return 0;
        String root;
        try { root = dir.getCanonicalPath(); }
        catch (Exception e) { return 0; }
        return clearInside(dir, root, keepPartials);
    }

    private static int clearInside(File dir, String root, boolean keepPartials) {
        int deleted = 0;
        File[] children = dir.listFiles();
        if (children == null) return 0;
        for (File child : children) {
            String canon;
            try { canon = child.getCanonicalPath(); }
            catch (Exception e) { continue; }
            if (!canon.startsWith(root + File.separator)) continue; // fuera: no tocar
            if (child.isDirectory()) {
                deleted += clearInside(child, root, keepPartials);
                File[] left = child.listFiles();
                if (left != null && left.length == 0) child.delete();
            } else if (child.isFile()) {
                if (keepPartials && (child.getName().endsWith(".part")
                        || child.getName().endsWith(".part.meta")
                        || child.getName().endsWith(".part.hlsmeta"))) continue;
                if (child.delete()) deleted++;
            }
        }
        return deleted;
    }

    /** Guarda datos + portada junto al audio descargado (sin red después). */
    public static void saveMetadata(File audioFile, OmegaExtractor.Item item,
                                    String mime, long bitrate) throws Exception {
        String json = "{"
                + "\"id\":\"" + Json.esc(item.id == null ? "" : item.id) + "\","
                + "\"title\":\"" + Json.esc(item.title) + "\","
                + "\"subtitle\":\"" + Json.esc(item.subtitle) + "\","
                + "\"duration\":\"" + Json.esc(item.duration) + "\","
                + "\"thumb\":\"" + Json.esc(item.thumb) + "\","
                + "\"mime\":\"" + Json.esc(mime == null ? "" : mime) + "\","
                + "\"bitrate\":" + bitrate
                + "}";
        File meta = new File(audioFile.getParentFile(), audioFile.getName() + ".json");
        try (OutputStream out = new FileOutputStream(meta)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }
        if (item.thumb != null && item.thumb.startsWith("http")) {
            try {
                File cover = new File(audioFile.getParentFile(), audioFile.getName() + ".jpg");
                download(item.thumb, cover, 0, null);
            } catch (Exception ignored) { /* la portada es opcional */ }
        }
    }

    public static OmegaExtractor.Item readMetadata(File audioFile) {
        File meta = new File(audioFile.getParentFile(), audioFile.getName() + ".json");
        if (!meta.exists()) return null;
        try (InputStream in = new FileInputStream(meta)) {
            byte[] data = new byte[(int) meta.length()];
            int read = 0, n;
            while ((n = in.read(data, read, data.length - read)) > 0) read += n;
            Object root = Json.parse(new String(data, 0, read, StandardCharsets.UTF_8));
            OmegaExtractor.Item it = new OmegaExtractor.Item();
            it.type = "song";
            it.id = Json.str(root, "id");
            it.title = orEmpty(Json.str(root, "title"));
            it.subtitle = orEmpty(Json.str(root, "subtitle"));
            it.duration = orEmpty(Json.str(root, "duration"));
            it.thumb = orEmpty(Json.str(root, "thumb"));
            return it;
        } catch (Exception e) { return null; }
    }

    private static String orEmpty(String s) { return s == null ? "" : s; }

    /** Nombre de archivo seguro para una canción descargada. */
    public static String fileNameFor(OmegaExtractor.Item item, String mime) {
        String ext = mime != null && mime.contains("webm") ? ".webm" : ".m4a";
        String base = (item.title == null ? "cancion" : item.title)
                .replaceAll("[^\\p{L}\\p{N} _-]", "").trim();
        if (base.length() > 60) base = base.substring(0, 60).trim();
        if (base.isEmpty()) base = "cancion";
        return base + " [" + (item.id == null ? "sin-id" : item.id) + "]" + ext;
    }
}
