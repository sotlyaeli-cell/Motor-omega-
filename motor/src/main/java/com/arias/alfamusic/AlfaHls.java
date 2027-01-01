package com.arias.alfamusic;

import com.arias.extractoromega.OmegaDownloader;
import com.arias.extractoromega.OmegaHls;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * HLS principal de AlfaMusic 1.2 (orden de Arias 2026-12-30: regresan
 * las rutas y HLS manda para ver el comportamiento en su HONOR).
 *
 * Vive en la capa de Alfa, no en el motor compartido, para no tocar
 * Redivider. Usa los parsers del motor (OmegaHls) y añade lo que el
 * parte del Científico midió: segmentos en paralelo x2 con caída a
 * secuencial si la red se atasca, reintento por segmento sin
 * reiniciar la canción, arranque con el primer segmento (el
 * progreso avisa desde el segmento 1) y calidad baja 233 como
 * escalón de emergencia cuando la alta se atasca dos veces.
 *
 * El manifiesto lo pide el servicio a IOS_PRODUCER; el de VISIONOS
 * solo entra como último recurso y queda marcado en el diagnóstico.
 */
public final class AlfaHls {

    public interface Progress {
        void onProgress(long done, long total, int segDone, int segTotal);
    }

    public static final class Result {
        public File file;
        public long bytes;
        public boolean complete;
        public boolean cancelled;
        public int itag;
        public long bitrate;
        public int segmentsDone;
        public int segments;
    }

    // ---------- diagnóstico del comportamiento (visible en Biblioteca) ----------
    public static volatile String lastMechanism = "—";
    public static volatile String lastReason = "aún sin canción en la 1.2";
    public static volatile String manifestOrigin = "—";
    public static volatile String parallelMode = "—";
    public static volatile String lastFailure = "";
    public static volatile int segmentsDone;
    public static volatile int segmentsTotal;
    public static volatile int stalls;
    public static volatile int retries;
    public static volatile int itag;
    public static volatile long lastBytes;
    public static volatile long lastMs;
    public static volatile long speedKbps;
    public static volatile boolean passed1Mb;

    public static String diagnosticText(String routerText) {
        StringBuilder b = new StringBuilder();
        b.append("HLS principal (AlfaMusic 1.2): las rutas regresaron y HLS manda; ")
         .append("clásica y WEB_REMIX quedan de respaldo.\n");
        b.append("Mecanismo de la última canción: ").append(lastMechanism)
         .append(" — ").append(lastReason).append("\n");
        if (routerText != null && !routerText.isEmpty())
            b.append(routerText).append("\n");
        b.append("Manifiesto HLS: ").append(manifestOrigin)
         .append(" · itag ").append(itag == 0 ? "—" : String.valueOf(itag))
         .append(" · modo ").append(parallelMode).append("\n");
        b.append("Segmentos: ").append(segmentsDone).append("/")
         .append(segmentsTotal)
         .append(" · atascos ").append(stalls)
         .append(" · reintentos ").append(retries).append("\n");
        b.append("Pasó de 1 MB: ").append(passed1Mb ? "sí" : "todavía no")
         .append(" · bajados ").append(lastBytes / 1024).append(" KB")
         .append(lastMs > 0 ? " en " + (lastMs / 1000.0) + " s" : "")
         .append(speedKbps > 0 ? " · " + speedKbps + " kbps" : "")
         .append("\n");
        if (!lastFailure.isEmpty())
            b.append("Fallo exacto: ").append(lastFailure).append("\n");
        return b.toString();
    }

    // Fetchers inyectables para pruebas sin red; en la app, HTTP real.
    static OmegaHls.TextFetcher textFetcher = OmegaHls::httpGetText;
    static OmegaHls.ByteFetcher byteFetcher = OmegaHls::httpGetBytes;

    /**
     * Reinicia el diagnóstico y los fetchers inyectados. Solo para
     * pruebas: les da orden-independencia sin tocar el comportamiento
     * de la app, donde el diagnóstico es una foto de la última canción.
     * El estado de cada descarga (segmento precargado incluido) ya es
     * local a download(), no estático.
     */
    static void resetForTests() {
        lastMechanism = "—";
        lastReason = "aún sin canción en la 1.2";
        manifestOrigin = "—";
        parallelMode = "—";
        lastFailure = "";
        segmentsDone = 0;
        segmentsTotal = 0;
        stalls = 0;
        retries = 0;
        itag = 0;
        lastBytes = 0;
        lastMs = 0;
        speedKbps = 0;
        passed1Mb = false;
        textFetcher = OmegaHls::httpGetText;
        byteFetcher = OmegaHls::httpGetBytes;
    }

    private AlfaHls() { }

    /**
     * Baja el HLS completo a dest. Paralelo x2 (precarga el siguiente
     * segmento mientras se escribe el actual); si un segmento falla,
     * se reintenta solo ese segmento una vez y el modo cae a
     * secuencial. Dos atascos seguidos en calidad alta lanzan
     * {@link StallException} para que el servicio pruebe la baja 233.
     */
    public static final class StallException extends Exception {
        StallException(String msg) { super(msg); }
    }

    public static Result download(String masterUrl, String origin, boolean saver,
                                  File dest, Progress progress,
                                  OmegaDownloader.CancelToken token,
                                  String userAgent) throws Exception {
        if (masterUrl == null || masterUrl.isEmpty())
            throw new IllegalStateException("HLS sin manifiesto");
        if (dest.getParentFile() != null) dest.getParentFile().mkdirs();
        long t0 = System.currentTimeMillis();
        manifestOrigin = origin;
        stalls = 0;
        retries = 0;
        lastFailure = "";
        segmentsDone = 0;
        segmentsTotal = 0;
        itag = 0;
        lastBytes = 0;
        lastMs = 0;
        speedKbps = 0;
        passed1Mb = false;
        parallelMode = "—";
        String master = textFetcher.get(masterUrl, userAgent);
        List<OmegaHls.Rendition> renditions = OmegaHls.parseMaster(master, masterUrl);
        OmegaHls.Rendition audio = OmegaHls.chooseAudio(renditions, saver);
        if (audio == null) {
            lastFailure = "HLS sin rendición de audio puro ("
                    + renditions.size() + " rendiciones)";
            throw new IllegalStateException(lastFailure);
        }
        String mediaText = textFetcher.get(audio.uri, userAgent);
        OmegaHls.MediaPlaylist media = OmegaHls.parseMedia(mediaText, audio.uri);
        if (media.segments.isEmpty()) {
            lastFailure = "HLS sin segmentos";
            throw new IllegalStateException(lastFailure);
        }
        if (!media.ended) {
            lastFailure = "HLS en vivo: se reproduce como manifiesto";
            throw new IllegalStateException(lastFailure);
        }

        Result r = new Result();
        r.itag = audio.itag;
        itag = audio.itag;
        r.bitrate = audio.bandwidth > 0 ? audio.bandwidth
                : (audio.itag == 234 ? 131_000 : audio.itag == 233 ? 49_000 : 0);
        r.segments = media.segments.size();
        segmentsTotal = r.segments;
        segmentsDone = 0;
        long estimatedTotal = r.bitrate > 0 && media.totalDurationSec > 0
                ? (long) (r.bitrate / 8.0 * media.totalDurationSec) : -1;

        File part = new File(dest.getParentFile(), dest.getName() + ".part");
        if (part.exists()) part.delete();
        parallelMode = "paralelo ×2";
        boolean parallel = true;
        int consecutiveStalls = 0;
        long existing = 0;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        byte[] pendingData = null; // precarga local a esta descarga
        try (FileOutputStream out = new FileOutputStream(part)) {
            Future<byte[]> nextFuture = null;
            for (int i = 0; i < media.segments.size(); i++) {
                if (token != null && token.cancelled()) { r.cancelled = true; break; }
                final int idx = i;
                // Precarga del siguiente segmento (paralelo x2).
                if (parallel && nextFuture == null && i + 1 < media.segments.size()) {
                    final String nextUri = media.segments.get(i + 1).uri;
                    nextFuture = pool.submit(new Callable<byte[]>() {
                        public byte[] call() throws Exception {
                            return byteFetcher.get(nextUri, userAgent);
                        }
                    });
                }
                byte[] data;
                try {
                    if (i > 0 && pendingData != null) {
                        data = pendingData;
                        pendingData = null;
                    } else {
                        data = byteFetcher.get(media.segments.get(idx).uri, userAgent);
                    }
                    if (data == null || data.length == 0)
                        throw new IllegalStateException("segmento vacío");
                    consecutiveStalls = 0;
                } catch (Exception e) {
                    // Atasco: reintentar SOLO este segmento, una vez,
                    // y caer a secuencial.
                    stalls++;
                    consecutiveStalls++;
                    retries++;
                    parallel = false;
                    parallelMode = "secuencial (cayó tras atasco)";
                    if (nextFuture != null) { nextFuture.cancel(true); nextFuture = null; }
                    pendingData = null;
                    if (!saver && consecutiveStalls >= 2)
                        throw new StallException("HLS alta se atascó dos veces seguidas ("
                                + e.getMessage() + "); escalón a calidad baja 233");
                    try {
                        data = byteFetcher.get(media.segments.get(idx).uri, userAgent);
                    } catch (Exception retryFail) {
                        stalls++;
                        consecutiveStalls++;
                        if (!saver)
                            throw new StallException("HLS alta se atascó dos veces seguidas ("
                                    + retryFail.getMessage()
                                    + "); escalón a calidad baja 233");
                        throw retryFail;
                    }
                    if (data == null || data.length == 0)
                        throw new IllegalStateException("HLS segmento " + (i + 1)
                                + "/" + media.segments.size() + " vacío tras reintento");
                }
                out.write(data);
                out.flush();
                existing += data.length;
                r.segmentsDone = i + 1;
                segmentsDone = i + 1;
                r.bytes = existing;
                lastBytes = existing;
                passed1Mb = existing > 1024L * 1024;
                if (progress != null)
                    progress.onProgress(existing, estimatedTotal, i + 1, r.segments);
                // Recoger la precarga para la siguiente vuelta.
                if (nextFuture != null) {
                    try {
                        pendingData = nextFuture.get();
                    } catch (Exception e) {
                        // La precarga falló: cuenta atasco y reintento;
                        // la siguiente vuelta lo pide en secuencial.
                        stalls++;
                        retries++;
                        pendingData = null;
                        parallel = false;
                        parallelMode = "secuencial (precarga falló)";
                    }
                    nextFuture = null;
                }
            }
        } catch (Exception e) {
            lastFailure = String.valueOf(e.getMessage());
            lastMs = System.currentTimeMillis() - t0;
            throw e;
        } finally {
            pool.shutdownNow();
        }
        lastMs = System.currentTimeMillis() - t0;
        speedKbps = lastMs > 0 ? lastBytes * 8 / lastMs : 0;
        r.complete = !r.cancelled && r.segmentsDone == media.segments.size();
        if (r.complete && !OmegaHls.integrityOk(existing, estimatedTotal)) {
            lastFailure = "HLS integridad: " + existing
                    + " bytes no cuadran con lo estimado (" + estimatedTotal + ")";
            throw new IllegalStateException(lastFailure);
        }
        if (r.complete) {
            if (dest.exists()) dest.delete();
            if (!part.renameTo(dest))
                throw new IllegalStateException("No se pudo finalizar la descarga HLS");
            r.file = dest;
        } else {
            r.file = part;
        }
        return r;
    }

}
