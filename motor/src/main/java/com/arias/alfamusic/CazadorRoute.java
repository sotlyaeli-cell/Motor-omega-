package com.arias.alfamusic;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.arias.extractoromega.Json;
import com.arias.extractoromega.OmegaDownloader;
import com.arias.extractoromega.OmegaExtractor;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ruta ÚNICA de AlfaMusic 0.6 (laboratorio, orden de Arias 2026-12-30):
 * WEB_REMIX con firma y parámetro n descifradas por el Cazador OMEGA.
 * Las demás rutas (VISIONOS, IOS_PRODUCER, HLS, router, etc.) no se
 * prueban aquí: si suena, suena por esta ruta y ninguna otra.
 *
 * Recetas incluidas: reproductor e03ac44d, cazadas y verificadas
 * carácter a carácter el 2026-12-30 (firma: cortar 3, voltear,
 * cortar 3, intercambiar 67, voltear; n: cierre extraído en
 * assets/cazador_n_transform.js). El sello de versión (sts) se lee
 * del reproductor descargado, no va fijo. Si la versión del
 * reproductor cambió, se re-caza firma (tabla de cadenas) y n
 * (candidata split/join + cierre iterativo en WebView oculta) y solo
 * se usa lo que pasa la verificación con vectores; si la re-caza no
 * verifica, se reporta el fallo exacto y no se usa receta dudosa.
 * Una sola identidad, sin rotación.
 */
public final class CazadorRoute {
    private CazadorRoute() { }

    public static final String ROUTE = "WEB_REMIX_MOVIL";
    static final String INCLUDED_PLAYER = "e03ac44d";
    static final String INCLUDED_OPS = "cortar3,voltear,cortar3,intercambiar67,voltear";
    // Alfa 1.1 (orden de Arias 2026-12-30): identidad de YouTube movil.
    // MWEB puro solo entrega SABR (probado en el entorno); la variante
    // movil que si entrega formatos firmados es WEB_REMIX con identidad
    // movil consistente: UA movil, osName Android, visitorData de
    // m.youtube.com y Origin de music.youtube.com. Una sola identidad.
    private static final String UA = "Mozilla/5.0 (Linux; Android 16; HONOR MRK-NX3) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) "
            + "Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final String DEFAULT_REMIX_VERSION = "1.20261213.16.00";
    private static final String EXCEPTION_PREFIX = "LDXn5aYJFyg0dP1Ca6sivYP_";
    /** Vector de comprobación de n (parte del Cazador 2026-12-30). */
    static final String N_TEST_IN = "DKRYfmt07CJQ";
    static final String N_TEST_OUT = "7g6njsbnhs";

    // Estado visible para el diagnóstico.
    public static volatile String playerVersion = INCLUDED_PLAYER;
    public static volatile String recipeWords = wordsOf(INCLUDED_OPS);
    public static volatile boolean rehunted = false;
    public static volatile boolean nVerified = false;
    public static volatile String lastFailure = "";
    public static volatile String lastResolve = "";
    public static volatile long lastDownloadBytes = 0;
    public static volatile long lastDownloadMs = 0;

    public static void noteDownload(long bytes, long ms) {
        if (bytes > 0 && ms > 0) { lastDownloadBytes = bytes; lastDownloadMs = ms; }
    }

    public static String diagnosticHeader() {
        StringBuilder b = new StringBuilder();
        b.append("Respaldo final: WEB_REMIX móvil (firma + n descifradas, Cazador OMEGA; MWEB puro solo SABR)\n");
        b.append("Reproductor: ").append(playerVersion)
         .append(rehunted ? " (re-cazado en el teléfono)" : " (receta incluida)").append("\n");
        b.append("Receta de firma: ").append(recipeWords).append("\n");
        b.append("Parámetro n: ").append(nVerified ? "verificado con vector" : "sin verificar todavía").append("\n");
        if (!lastResolve.isEmpty()) b.append("Última resolución: ").append(lastResolve).append("\n");
        if (lastDownloadBytes > 0 && lastDownloadMs > 0) {
            long kbps = lastDownloadBytes * 8 / lastDownloadMs;
            b.append("Última descarga: ").append(lastDownloadBytes / 1024)
             .append(" KB en ").append(String.format("%.1f", lastDownloadMs / 1000.0))
             .append(" s (").append(kbps).append(" kbps)\n");
        }
        if (!OmegaDownloader.lastStrategy.isEmpty()) {
            b.append("Estrategia de descarga: ").append(OmegaDownloader.lastStrategy).append("\n");
            if (!OmegaDownloader.lastTramos.isEmpty())
                b.append("Bytes por tramo: ").append(OmegaDownloader.lastTramos).append("\n");
            b.append("Pasó de 1 MB: ").append(OmegaDownloader.lastBytes > 1000000
                    ? "sí (" + (OmegaDownloader.lastBytes / 1024) + " KB)" : "todavía no").append("\n");
            if (OmegaDownloader.lastBytes > 0 && OmegaDownloader.lastMs > 0)
                b.append("Velocidad total: ")
                 .append(OmegaDownloader.lastBytes * 8 / OmegaDownloader.lastMs)
                 .append(" kbps\n");
            b.append("Peticiones al enlace por canción: ").append(OmegaDownloader.songRequests).append(" (camino feliz: 1)\n");
            if (!OmegaDownloader.lastFailureKind.isEmpty())
                b.append("Tipo de corte: ").append(OmegaDownloader.lastFailureKind)
                 .append(" con ").append(OmegaDownloader.lastCutBytes).append(" bytes\n");
            if (!OmegaDownloader.lastFailure.isEmpty())
                b.append("Fallo de descarga: ").append(OmegaDownloader.lastFailure).append("\n");
        }
        if (!lastFailure.isEmpty()) b.append("Último fallo exacto: ").append(lastFailure).append("\n");
        return b.toString();
    }

    // ---------- estado persistente del cazador ----------
    private static final class State {
        String playerVersion = "";
        String playerUrl = "";
        long sts = 0;
        String ops = "";
        String nJs = "";
        String remixVersion = DEFAULT_REMIX_VERSION;
        String visitorData = "";
        boolean rehunted = false;
    }

    private static State loadState(Context ctx) {
        State s = new State();
        try {
            File f = new File(ctx.getFilesDir(), "cazador-omega.properties");
            if (f.isFile()) {
                Properties p = new Properties();
                try (InputStream in = new FileInputStream(f)) { p.load(in); }
                s.playerVersion = p.getProperty("playerVersion", "");
                s.playerUrl = p.getProperty("playerUrl", "");
                s.sts = Long.parseLong(p.getProperty("sts", "0"));
                s.ops = p.getProperty("ops", "");
                s.remixVersion = p.getProperty("remixVersion", DEFAULT_REMIX_VERSION);
                s.visitorData = p.getProperty("visitorData", "");
                s.rehunted = "1".equals(p.getProperty("rehunted", "0"));
            }
            File nf = new File(ctx.getFilesDir(), "cazador-n.js");
            if (nf.isFile()) s.nJs = new String(readAll(new FileInputStream(nf)),
                    StandardCharsets.UTF_8);
        } catch (Exception ignored) { }
        return s;
    }

    private static void saveState(Context ctx, State s) {
        try {
            Properties p = new Properties();
            p.setProperty("playerVersion", s.playerVersion);
            p.setProperty("playerUrl", s.playerUrl);
            p.setProperty("sts", String.valueOf(s.sts));
            p.setProperty("ops", s.ops);
            p.setProperty("remixVersion", s.remixVersion);
            p.setProperty("visitorData", s.visitorData);
            p.setProperty("rehunted", s.rehunted ? "1" : "0");
            try (OutputStream out = new FileOutputStream(
                    new File(ctx.getFilesDir(), "cazador-omega.properties"))) {
                p.store(out, "Cazador OMEGA AlfaMusic");
            }
            if (s.nJs != null && !s.nJs.isEmpty()) {
                try (OutputStream out = new FileOutputStream(
                        new File(ctx.getFilesDir(), "cazador-n.js"))) {
                    out.write(s.nJs.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Exception ignored) { }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return bos.toByteArray();
    }

    // ---------- HTTP ----------
    private static String httpGet(String url, int timeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept-Language", "es-MX,es;q=0.9");
        int code = c.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        String body = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
        if (code < 200 || code >= 300)
            throw new Exception("HTTP " + code + " al pedir " + hostOf(url));
        return body;
    }

    private static String hostOf(String url) {
        try { return new URL(url).getHost(); } catch (Exception e) { return url; }
    }

    // ---------- reproductor: versión, sello y recetas ----------
    private static synchronized State ensurePlayer(Context ctx, String videoId,
                                                   OmegaExtractor.Diag diag) throws Exception {
        State s = loadState(ctx);
        // Versión actual del reproductor desde la página del video.
        String html = httpGet("https://m.youtube.com/watch?v=" + videoId, 20000);
        Matcher vdm = Pattern.compile("\"visitorData\"\\s*:\\s*\"([^\"]+)\"").matcher(html);
        if (vdm.find()) s.visitorData = vdm.group(1);
        Matcher jm = Pattern.compile("\"jsUrl\"\\s*:\\s*\"([^\"]+)\"").matcher(html);
        if (!jm.find()) throw new Exception("la página del video no trajo jsUrl del reproductor");
        String jsUrl = jm.group(1).replace("\\/", "/");
        if (jsUrl.startsWith("/")) jsUrl = "https://m.youtube.com" + jsUrl;
        Matcher vm = Pattern.compile("/s/player/([^/]+)/").matcher(jsUrl);
        String version = vm.find() ? vm.group(1) : "";
        if (version.isEmpty()) throw new Exception("no se leyó la versión del reproductor");

        boolean cachedOk = version.equals(s.playerVersion) && s.sts > 0
                && !s.ops.isEmpty() && !s.nJs.isEmpty();
        if (cachedOk) {
            saveState(ctx, s);
            playerVersion = version; recipeWords = wordsOf(s.ops); rehunted = s.rehunted;
            return s;
        }
        if (diag != null) diag.log("Cazador: reproductor " + version
                + (version.equals(INCLUDED_PLAYER) ? ", receta incluida" : ", re-cazando…"));
        String baseJs = httpGet(jsUrl, 30000);
        Matcher sm = Pattern.compile("signatureTimestamp\\s*:\\s*(\\d+)").matcher(baseJs);
        if (!sm.find()) throw new Exception("el reproductor " + version
                + " no trajo signatureTimestamp legible");
        s.sts = Long.parseLong(sm.group(1));
        s.playerVersion = version;
        s.playerUrl = jsUrl;
        if (version.equals(INCLUDED_PLAYER)) {
            s.ops = INCLUDED_OPS;
            s.nJs = readAsset(ctx, "cazador_n_transform.js");
            s.rehunted = false;
            verifyIncludedN(ctx, s.nJs);
        } else {
            // Re-caza completa y verificada antes de usar nada.
            String ops = huntSignatureOps(baseJs);
            if (ops == null) throw new Exception("re-caza de firma falló en reproductor "
                    + version + ": forma no reconocida");
            NHunt hunt = huntN(baseJs, ops);
            if (hunt == null) throw new Exception("re-caza de n falló en reproductor "
                    + version + ": candidata no localizada");
            String closure = buildNClosure(ctx, baseJs, hunt);
            if (closure == null) throw new Exception("re-caza de n falló en reproductor "
                    + version + ": el cierre no verificó con vectores");
            s.ops = ops;
            s.nJs = closure;
            s.rehunted = true;
        }
        saveState(ctx, s);
        playerVersion = version; recipeWords = wordsOf(s.ops); rehunted = s.rehunted;
        return s;
    }

    private static String readAsset(Context ctx, String name) throws Exception {
        return new String(readAll(ctx.getAssets().open(name)), StandardCharsets.UTF_8);
    }

    /** Texto entre comillas listo para JS/JSON (Json.esc no las pone). */
    private static String q(String v) { return "\"" + Json.esc(v) + "\""; }

    private static void verifyIncludedN(Context ctx, String nJs) throws Exception {
        String out = JsRunner.eval(ctx, nJs + "\n;transform(" + q(N_TEST_IN) + ");");
        if (!N_TEST_OUT.equals(out))
            throw new Exception("la transformación de n incluida no verificó (salió "
                    + out + ")");
        nVerified = true;
    }

    // ---------- resolución WEB_REMIX ----------
    public static OmegaExtractor.Audio resolve(Context ctx, String videoId,
            OmegaExtractor.Quality quality, OmegaExtractor.Diag diag,
            Set<String> excluded) throws Exception {
        List<String> attempts = new ArrayList<>();
        try {
            if (excluded != null && excluded.contains(ROUTE))
                throw new Exception("WEB_REMIX de respaldo ya falló en este intento");
            State s = ensurePlayer(ctx, videoId, diag);
            if (diag != null) diag.log("Probando WEB_REMIX de respaldo…");
            Map<String, Object> resp = playerRequest(videoId, s);
            String status = Json.str(Json.path(resp, "playabilityStatus"), "status");
            if (!"OK".equals(status)) {
                String reason = Json.str(Json.path(resp, "playabilityStatus"), "reason");
                if (reason != null && reason.toLowerCase().contains("reload")
                        || "RELOAD_PAGE".equals(status)) {
                    // Versión WEB_REMIX vieja: refrescar y reintentar una vez.
                    String fresh = refreshRemixVersion();
                    if (fresh != null && !fresh.equals(s.remixVersion)) {
                        s.remixVersion = fresh;
                        saveState(ctx, s);
                        resp = playerRequest(videoId, s);
                        status = Json.str(Json.path(resp, "playabilityStatus"), "status");
                        reason = Json.str(Json.path(resp, "playabilityStatus"), "reason");
                    }
                }
                if (!"OK".equals(status))
                    throw new Exception("WEB_REMIX móvil respondió " + status
                            + (reason == null || reason.isEmpty() ? "" : ": " + reason));
            }
            List<Object> formats = Json.arr(Json.path(resp, "streamingData", "adaptiveFormats"));
            Map<String, Object> best = pickFormat(formats, quality);
            if (best == null)
                throw new Exception("WEB_REMIX móvil no entregó formatos de audio con firma cifrada"
                        + " (formatos: " + formats.size() + ")");
            String cipher = Json.str(best, "signatureCipher");
            Map<String, String> parts = parseQuery(cipher);
            String baseUrl = parts.get("url");
            String sigEnc = parts.get("s");
            String sp = parts.containsKey("sp") ? parts.get("sp") : "sig";
            if (baseUrl == null || sigEnc == null)
                throw new Exception("signatureCipher incompleto en WEB_REMIX móvil");
            String sig = applyOps(sigEnc, s.ops);
            String url = baseUrl;
            String n = queryParam(url, "n");
            if (n != null && !n.isEmpty()) {
                String tn = JsRunner.eval(ctx, s.nJs + "\n;transform(" + q(n) + ");");
                if (tn == null || tn.isEmpty() || tn.equals(n)
                        || tn.startsWith(EXCEPTION_PREFIX))
                    throw new Exception("la transformación de n no entregó valor válido");
                nVerified = true;
                url = replaceQueryParam(url, "n", tn);
            }
            url += (url.contains("?") ? "&" : "?") + sp + "="
                    + URLEncoder.encode(sig, "UTF-8");
            OmegaExtractor.Audio a = new OmegaExtractor.Audio();
            a.url = url;
            a.client = ROUTE;
            a.userAgent = UA;
            a.mime = Json.str(best, "mimeType");
            a.bitrate = (long) num(best.get("bitrate"));
            a.itag = (int) num(best.get("itag"));
            a.contentLength = (long) num(best.get("contentLength"));
            a.approxDurationMs = (long) num(best.get("approxDurationMs"));
            a.audioSampleRate = (int) num(best.get("audioSampleRate"));
            a.audioChannels = (int) num(best.get("audioChannels"));
            a.deciphered = true;
            a.mechanism = "CLASSIC";
            long exp = expiryOf(url);
            if (exp > 0) a.expiresAtMs = exp;
            lastResolve = "WEB_REMIX móvil itag " + a.itag + " · " + (a.bitrate / 1000)
                    + " kbps · " + (a.mime == null ? "" : a.mime.split(";")[0])
                    + " · reproductor " + s.playerVersion
                    + (s.rehunted ? " re-cazado" : " receta incluida");
            lastFailure = "";
            attempts.add(lastResolve);
            return a;
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            lastFailure = msg;
            attempts.add("WEB_REMIX móvil: " + msg);
            throw new Exception(
                    "WEB_REMIX de respaldo no entregó audio. " + msg, e);
        }
    }

    private static Map<String, Object> playerRequest(String videoId, State s) throws Exception {
        String body = "{\"context\":{\"client\":{\"clientName\":\"WEB_REMIX\","
                + "\"clientVersion\":" + q(s.remixVersion)
                + ",\"hl\":\"es\",\"gl\":\"MX\",\"utcOffsetMinutes\":-360,"
                + (s.visitorData.isEmpty() ? "" : "\"visitorData\":" + q(s.visitorData) + ",")
                + "\"osName\":\"Android\",\"osVersion\":\"16\"}},"
                + "\"videoId\":" + q(videoId) + ","
                + "\"playbackContext\":{\"contentPlaybackContext\":{"
                + "\"html5Preference\":\"HTML5_PREF_WANTS\","
                + "\"signatureTimestamp\":" + s.sts + "}},"
                + "\"racyCheckOk\":true,\"contentCheckOk\":true}";
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                .openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(20000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("X-YouTube-Client-Name", "67");
        c.setRequestProperty("X-YouTube-Client-Version", s.remixVersion);
        c.setRequestProperty("Origin", "https://music.youtube.com");
        c.setRequestProperty("Accept-Language", "es-MX,es;q=0.9");
        try (OutputStream out = c.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        String text = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
        if (code < 200 || code >= 300)
            throw new Exception("WEB_REMIX móvil player HTTP " + code);
        return Json.obj(Json.parse(text));
    }

    private static String refreshRemixVersion() {
        try {
            String html = httpGet("https://music.youtube.com/", 15000);
            Matcher m = Pattern.compile("\"clientName\"\\s*:\\s*\"WEB_REMIX\"[^}]{0,200}?"
                    + "\"clientVersion\"\\s*:\\s*\"([^\"]+)\"").matcher(html);
            if (m.find()) return m.group(1);
            m = Pattern.compile("\"INNERTUBE_CLIENT_VERSION\"\\s*:\\s*\"([^\"]+)\"").matcher(html);
            if (m.find()) return m.group(1);
        } catch (Exception ignored) { }
        return null;
    }

    private static Map<String, Object> pickFormat(List<Object> formats,
                                                  OmegaExtractor.Quality quality) {
        Map<String, Object> best = null;
        long bestScore = Long.MIN_VALUE;
        for (Object o : formats) {
            Map<String, Object> f = Json.obj(o);
            String mime = Json.str(f, "mimeType");
            if (mime == null || !mime.startsWith("audio")) continue;
            String cipher = Json.str(f, "signatureCipher");
            if (cipher == null || cipher.isEmpty()) continue; // solo ruta con firma
            long bitrate = (long) num(f.get("bitrate"));
            long score = bitrate;
            boolean aac = mime.contains("mp4");
            if (quality == OmegaExtractor.Quality.AAC) score += aac ? 1_000_000 : 0;
            if (quality == OmegaExtractor.Quality.OPUS) score += aac ? 0 : 1_000_000;
            if (quality == OmegaExtractor.Quality.SAVER)
                score = -(Math.abs(bitrate - 64000)) + (aac ? 1000 : 0);
            if (score > bestScore) { bestScore = score; best = f; }
        }
        return best;
    }

    private static double num(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        try { return Double.parseDouble(String.valueOf(o)); } catch (Exception e) { return 0; }
    }

    private static Map<String, String> parseQuery(String q) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        for (String pair : q.split("&")) {
            int i = pair.indexOf('=');
            if (i > 0) out.put(URLDecoder.decode(pair.substring(0, i), "UTF-8"),
                    URLDecoder.decode(pair.substring(i + 1), "UTF-8"));
        }
        return out;
    }

    private static String queryParam(String url, String name) {
        Matcher m = Pattern.compile("[?&]" + name + "=([^&]*)").matcher(url);
        if (!m.find()) return null;
        try { return URLDecoder.decode(m.group(1), "UTF-8"); }
        catch (Exception e) { return m.group(1); }
    }

    private static String replaceQueryParam(String url, String name, String value)
            throws Exception {
        return url.replaceFirst("([?&]" + name + "=)[^&]*",
                "$1" + Matcher.quoteReplacement(URLEncoder.encode(value, "UTF-8")));
    }

    private static long expiryOf(String url) {
        String e = queryParam(url, "expire");
        try { return e == null ? 0 : Long.parseLong(e) * 1000L; }
        catch (Exception ex) { return 0; }
    }

    /** Valida el enlace pidiendo un rango más allá de 1 MB. */
    public static int validate(OmegaExtractor.Audio a) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(a.url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", a.userAgent);
        c.setRequestProperty("Range", "bytes=1048576-1064960");
        int code = c.getResponseCode();
        try { if (c.getInputStream() != null) c.getInputStream().close(); }
        catch (Exception ignored) { }
        c.disconnect();
        return code;
    }

    /** Auto-prueba del respaldo WEB_REMIX: resuelve y mide entrega por rangos. */
    public static List<String> selfTest(Context ctx, String videoId) {
        List<String> lines = new ArrayList<>();
        lines.add(diagnosticHeader().trim());
        String id = videoId == null || videoId.isEmpty() ? "dQw4w9WgXcQ" : videoId;
        try {
            OmegaExtractor.Audio a = resolve(ctx, id, OmegaExtractor.Quality.AUTO, null, null);
            lines.add("Resolución WEB_REMIX móvil: OK · itag " + a.itag + " · "
                    + (a.bitrate / 1000) + " kbps");
            long t0 = System.currentTimeMillis();
            long bytes = 0;
            int code = -1;
            HttpURLConnection c = (HttpURLConnection) new URL(a.url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", a.userAgent);
            c.setRequestProperty("Range", "bytes=0-2097151");
            code = c.getResponseCode();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) bytes += n;
            }
            long ms = Math.max(1, System.currentTimeMillis() - t0);
            noteDownload(bytes, ms);
            lines.add("Entrega por rangos: HTTP " + code + " · " + (bytes / 1024)
                    + " KB en " + String.format("%.1f", ms / 1000.0) + " s ("
                    + (bytes * 8 / ms) + " kbps)");
            lines.add(bytes > 1048576
                    ? "Veredicto: el respaldo WEB_REMIX entrega más allá de 1 MB."
                    : "Veredicto: entregó poco; revisa la red y el fallo exacto.");
        } catch (Exception e) {
            lines.add("Fallo exacto: " + (e.getMessage() == null ? e : e.getMessage()));
        }
        return lines;
    }

    // ---------- receta de firma: aplicar y palabras ----------
    static String applyOps(String sig, String ops) {
        List<Character> a = new ArrayList<>();
        for (int i = 0; i < sig.length(); i++) a.add(sig.charAt(i));
        for (String op : ops.split(",")) {
            if (a.isEmpty()) break;
            if (op.equals("voltear")) {
                Collections.reverse(a);
            } else if (op.startsWith("cortar")) {
                int n = Math.min(Integer.parseInt(op.substring(6)), a.size());
                for (int i = 0; i < n; i++) a.remove(0);
            } else if (op.startsWith("intercambiar")) {
                int idx = ((Integer.parseInt(op.substring(12)) % a.size()) + a.size())
                        % a.size();
                Character t = a.get(0); a.set(0, a.get(idx)); a.set(idx, t);
            }
        }
        StringBuilder b = new StringBuilder();
        for (Character c : a) b.append(c.charValue());
        return b.toString();
    }

    static String wordsOf(String ops) {
        List<String> w = new ArrayList<>();
        for (String op : ops.split(",")) {
            if (op.equals("voltear")) w.add("voltear");
            else if (op.startsWith("cortar")) w.add("cortar " + op.substring(6));
            else if (op.startsWith("intercambiar"))
                w.add("intercambiar con posición " + op.substring(12));
        }
        return String.join(", ", w);
    }

    // ---------- cacería: tabla de cadenas del reproductor ----------
    static final String IDENT = "[A-Za-z_$][A-Za-z0-9_$]*";

    /** Escaneo manual: la regex sobre la tabla gigante desborda en Java. */
    private static int[] tableSpan(String js) {
        int start = js.indexOf("g.d='");
        if (start < 0) return null;
        int i = start + 5;
        while (i < js.length()) {
            char c = js.charAt(i);
            if (c == '\\') { i += 2; continue; }
            if (c == '\'') break;
            i++;
        }
        String tail = "'.split(\"{\")";
        if (!js.startsWith(tail, i)) return null;
        return new int[]{start, start + 5, i, i + tail.length()};
    }

    static List<String> parseTable(String js) {
        int[] span = tableSpan(js);
        if (span == null) return null;
        String raw = unescapeJs(js.substring(span[1], span[2]));
        List<String> table = new ArrayList<>();
        Collections.addAll(table, raw.split("\\{", -1));
        return table;
    }

    static String tableText(String js) {
        int[] span = tableSpan(js);
        return span == null ? null : js.substring(span[0], span[3]);
    }

    private static String unescapeJs(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 'n': b.append('\n'); break;
                    case 't': b.append('\t'); break;
                    case 'r': b.append('\r'); break;
                    case 'x':
                        if (i + 2 < s.length()) {
                            b.append((char) Integer.parseInt(s.substring(i + 1, i + 3), 16));
                            i += 2;
                        } break;
                    case 'u':
                        if (i + 4 < s.length()) {
                            b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                            i += 4;
                        } break;
                    default: b.append(n);
                }
            } else b.append(c);
        }
        return b.toString();
    }

    /** Fragmento balanceado desde la llave en inicio; devuelve [texto, fin]. */
    static Object[] balanced(String js, int start) {
        int depth = 0;
        boolean inStr = false, inTpl = false, esc = false;
        char quote = 0;
        for (int i = start; i < js.length(); i++) {
            char c = js.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\' && (inStr || inTpl)) { esc = true; continue; }
            if (inStr) { if (c == quote) inStr = false; continue; }
            if (inTpl) { if (c == '`') inTpl = false; continue; }
            if (c == '"' || c == '\'') { inStr = true; quote = c; continue; }
            if (c == '`') { inTpl = true; continue; }
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return new Object[]{js.substring(start, i + 1), i + 1};
            }
        }
        return null;
    }

    private static int idxOf(List<String> table, String v) { return table.indexOf(v); }
    private static int jsNum(String t) { return (int) Double.parseDouble(t); }

    /** Caza la receta de firma por la tabla de cadenas; null si no verifica. */
    static String huntSignatureOps(String js) {
        List<String> table = parseTable(js);
        if (table == null) return null;
        int iSplice = idxOf(table, "splice"), iReverse = idxOf(table, "reverse");
        int iLength = idxOf(table, "length"), iSplit = idxOf(table, "split");
        int iJoin = idxOf(table, "join"), iEmpty = idxOf(table, "");
        if (iSplice < 0 || iReverse < 0 || iLength < 0 || iSplit < 0 || iJoin < 0)
            return null;
        // Ayudantes con cortar/voltear/intercambiar clasificados.
        Matcher vm = Pattern.compile("var\\s+(" + IDENT + ")\\s*=\\s*\\{").matcher(js);
        while (vm.find()) {
            String window = js.substring(vm.start(), Math.min(js.length(), vm.start() + 700));
            if (!window.contains("g.d[" + iSplice + "]")
                    && !window.contains("g.d[" + iReverse + "]")) continue;
            int open = js.indexOf('{', vm.start());
            Object[] frag = balanced(js, open);
            if (frag == null || ((String) frag[0]).length() > 2000) continue;
            Map<String, String> methods = new LinkedHashMap<>();
            Matcher mm = Pattern.compile("(" + IDENT + ")\\s*:\\s*function\\s*\\([^)]*\\)\\s*\\{")
                    .matcher((String) frag[0]);
            while (mm.find()) {
                int mo = ((String) frag[0]).indexOf('{', mm.start());
                Object[] body = balanced((String) frag[0], mo);
                if (body == null) continue;
                String b = (String) body[0];
                String kind = null;
                if (b.contains("g.d[" + iSplice + "]") && b.contains("(0,")) kind = "cortar";
                else if (b.contains("g.d[" + iReverse + "]")) kind = "voltear";
                else if (b.contains("[0]") && b.contains("%")
                        && b.contains("g.d[" + iLength + "]")) kind = "intercambiar";
                methods.put(mm.group(1), kind);
            }
            if (!methods.containsValue("cortar") || !methods.containsValue("voltear")
                    || !methods.containsValue("intercambiar")) continue;
            String helper = vm.group(1);
            Pattern callPat = Pattern.compile(Pattern.quote(helper)
                    + "\\[g\\.d\\[(" + IDENT + ")\\^(\\d+(?:[eE]\\d+)?)\\]\\]"
                    + "\\(\\s*(" + IDENT + ")\\s*,\\s*"
                    + "(?:(\\d+(?:[eE]\\d+)?)|(" + IDENT + ")\\^(\\d+(?:[eE]\\d+)?))\\s*\\)");
            List<Matcher> calls = new ArrayList<>();
            Matcher cm = callPat.matcher(js);
            while (cm.find()) {
                Matcher copy = callPat.matcher(js);
                copy.region(cm.start(), cm.end());
                if (copy.find()) calls.add(copy);
            }
            // Grupos de llamadas consecutivas separadas solo por , o ;
            List<List<Matcher>> groups = new ArrayList<>();
            for (Matcher call : calls) {
                if (!groups.isEmpty()
                        && call.start() - groups.get(groups.size() - 1)
                                .get(groups.get(groups.size() - 1).size() - 1).end() <= 3)
                    groups.get(groups.size() - 1).add(call);
                else {
                    List<Matcher> g = new ArrayList<>();
                    g.add(call);
                    groups.add(g);
                }
            }
            for (List<Matcher> group : groups) {
                if (group.size() < 3) continue;
                String keyVar = group.get(0).group(1);
                String variable = group.get(0).group(3);
                boolean same = true;
                for (Matcher g : group)
                    if (!keyVar.equals(g.group(1)) || !variable.equals(g.group(3)))
                        same = false;
                if (!same) continue;
                String before = js.substring(Math.max(0, group.get(0).start() - 250),
                        group.get(0).start());
                String after = js.substring(group.get(group.size() - 1).end(),
                        Math.min(js.length(), group.get(group.size() - 1).end() + 250));
                String kv = Pattern.quote(keyVar);
                Matcher mSplit = Pattern.compile("\\[g\\.d\\[" + kv
                        + "\\^(\\d+(?:[eE]\\d+)?)\\]\\]\\(g\\.d\\[" + kv
                        + "\\^(\\d+(?:[eE]\\d+)?)\\]\\)\\s*[,;]\\s*$").matcher(before);
                Matcher mJoin = Pattern.compile("^\\s*[,;]\\s*(?:[^;]{0,40}?)"
                        + Pattern.quote(variable) + "\\[g\\.d\\[" + kv
                        + "\\^(\\d+(?:[eE]\\d+)?)\\]\\]\\(g\\.d\\[" + kv
                        + "\\^(\\d+(?:[eE]\\d+)?)\\]\\)").matcher(after);
                if (!mSplit.find() || !mJoin.find()) continue;
                int clave = jsNum(mSplit.group(1)) ^ iSplit;
                boolean consistent =
                        "split".equals(tableGet(table, clave ^ jsNum(mSplit.group(1))))
                        && "".equals(tableGet(table, clave ^ jsNum(mSplit.group(2))))
                        && "join".equals(tableGet(table, clave ^ jsNum(mJoin.group(1))))
                        && "".equals(tableGet(table, clave ^ jsNum(mJoin.group(2))));
                if (!consistent) continue;
                List<String> ops = new ArrayList<>();
                boolean ok = true;
                for (Matcher g : group) {
                    String method = tableGet(table, clave ^ jsNum(g.group(2)));
                    String kind = method == null ? null : methods.get(method);
                    if (kind == null) { ok = false; break; }
                    int value;
                    if (g.group(4) != null) value = jsNum(g.group(4));
                    else if (keyVar.equals(g.group(5))) value = clave ^ jsNum(g.group(6));
                    else { ok = false; break; }
                    ops.add(kind.equals("voltear") ? "voltear" : kind + value);
                }
                if (ok && !ops.isEmpty()) return String.join(",", ops);
            }
        }
        return null;
    }

    private static String tableGet(List<String> table, int i) {
        return i >= 0 && i < table.size() ? table.get(i) : null;
    }

    // ---------- cacería de n ----------
    static final class NHunt {
        String funcName;
        int clave;
        int argA, argB;
        String funcText;
    }

    /** Pares codificados método/argumento: posiciones y clave si fuera ese par. */
    private static List<int[]> codedPairs(String js, List<String> table,
                                          String method, String arg) {
        List<int[]> out = new ArrayList<>();
        int im = idxOf(table, method), ia = idxOf(table, arg);
        if (im < 0 || ia < 0) return out;
        int target = im ^ ia;
        Matcher m = Pattern.compile("\\[g\\.d\\[(" + IDENT + ")\\^(\\d+)\\]\\]"
                + "\\(g\\.d\\[(" + IDENT + ")\\^(\\d+)\\]([,\\))])").matcher(js);
        while (m.find()) {
            if (!m.group(1).equals(m.group(3))) continue;
            if ((Integer.parseInt(m.group(2)) ^ Integer.parseInt(m.group(4))) != target)
                continue;
            out.add(new int[]{m.start(), Integer.parseInt(m.group(2)) ^ im});
        }
        return out;
    }

    /** Función envolvente de una posición: [nombre, inicio, fin, texto]. */
    static Object[] enclosingFunction(String js, int pos) {
        int from = Math.max(0, pos - 8000);
        String window = js.substring(from, pos);
        Matcher m = Pattern.compile("(?:(" + IDENT + ")\\s*=\\s*function|function\\s+("
                + IDENT + "))\\s*\\([^)]*\\)\\s*\\{").matcher(window);
        Matcher last = null;
        while (m.find()) {
            Matcher copy = Pattern.compile("(?:(" + IDENT + ")\\s*=\\s*function|function\\s+("
                    + IDENT + "))\\s*\\([^)]*\\)\\s*\\{").matcher(window);
            copy.region(m.start(), m.end());
            if (copy.find()) last = copy;
        }
        if (last == null) return null;
        String name = last.group(1) != null ? last.group(1) : last.group(2);
        int start = from + last.start();
        int open = js.indexOf('{', start);
        Object[] body = balanced(js, open);
        if (body == null) return null;
        return new Object[]{name, start, body[1], js.substring(start, (Integer) body[1])};
    }

    /**
     * Localiza la transformación de n: candidata split/join con la misma
     * clave (distinta de la de la firma), arreglo interno con [2]= y un
     * llamador cuyos argumentos literales dan la clave y que después
     * fija el parámetro n codificado. Null si no se localiza con rastro.
     */
    static NHunt huntN(String js, String signatureOps) {
        List<String> table = parseTable(js);
        if (table == null) return null;
        List<int[]> splits = codedPairs(js, table, "split", "");
        List<int[]> joins = codedPairs(js, table, "join", "");
        int iSet = idxOf(table, "set"), iN = idxOf(table, "n");
        for (int[] split : splits) {
            int clave = split[1];
            boolean hasJoin = false;
            for (int[] join : joins)
                if (join[1] == clave && join[0] > split[0]
                        && join[0] - split[0] < 6000) hasJoin = true;
            if (!hasJoin) continue;
            Object[] env = enclosingFunction(js, split[0]);
            if (env == null) continue;
            String funcName = (String) env[0];
            String funcText = (String) env[3];
            if (!funcText.contains("[2]=") && !funcText.contains("[2] =")) continue;
            // Llamadores FUNC(arg, arg, var) con clave calculable = clave.
            Pattern callPat = Pattern.compile("(?<![A-Za-z0-9_$.])"
                    + Pattern.quote(funcName) + "\\(\\s*"
                    + "(\\d+(?:[eE]\\d+)?|" + IDENT + "\\s*\\^\\s*\\d+(?:[eE]\\d+)?)"
                    + "\\s*,\\s*"
                    + "(\\d+(?:[eE]\\d+)?|" + IDENT + "\\s*\\^\\s*\\d+(?:[eE]\\d+)?)"
                    + "\\s*,\\s*" + IDENT + "\\s*\\)");
            Matcher cm = callPat.matcher(js);
            while (cm.find()) {
                if (cm.start() >= (Integer) env[1] && cm.start() < (Integer) env[2])
                    continue;
                int[] a = constVar(cm.group(1)), b = constVar(cm.group(2));
                if (a == null || b == null || a[1] != b[1]) continue;
                if ((a[0] ^ b[0]) != clave) continue;
                // Después debe fijar n codificado con la clave del llamador.
                String after = js.substring(cm.end(),
                        Math.min(js.length(), cm.end() + 400));
                if (!fixesCodedN(after, table, iSet, iN)) continue;
                int argA, argB;
                if (a[1] == -1 && b[1] == -1) {
                    argA = a[0]; argB = b[0];
                } else {
                    // Argumentos v^c: v es la clave de la función que
                    // llama; se deriva de los llamadores de esa función
                    // y se elige la que da un selector de rama chico.
                    Object[] callerEnv = enclosingFunction(js, cm.start());
                    if (callerEnv == null) continue;
                    int[] derived = deriveArgs(js, (String) callerEnv[0], a[0], b[0]);
                    if (derived == null) continue;
                    argA = derived[0]; argB = derived[1];
                }
                NHunt h = new NHunt();
                h.funcName = funcName;
                h.clave = clave;
                h.argA = argA;
                h.argB = argB;
                h.funcText = funcText;
                return h;
            }
        }
        return null;
    }

    private static boolean fixesCodedN(String after, List<String> table, int iSet, int iN) {
        if (iSet < 0 || iN < 0) return false;
        int target = iSet ^ iN;
        Matcher m = Pattern.compile("\\[g\\.d\\[(" + IDENT + ")\\^(\\d+)\\]\\]"
                + "\\(g\\.d\\[(" + IDENT + ")\\^(\\d+)\\],").matcher(after);
        while (m.find()) {
            if (!m.group(1).equals(m.group(3))) continue;
            if ((Integer.parseInt(m.group(2)) ^ Integer.parseInt(m.group(4))) == target)
                return true;
        }
        return false;
    }

    /** [constante, hash de variable o -1] de "123" o "v^456". */
    private static int[] constVar(String expr) {
        expr = expr.replace(" ", "");
        int caret = expr.indexOf('^');
        try {
            if (caret < 0) return new int[]{jsNum(expr), -1};
            return new int[]{jsNum(expr.substring(caret + 1)),
                    expr.substring(0, caret).hashCode()};
        } catch (Exception e) { return null; }
    }

    /**
     * Argumentos reales de una llamada v^c1, v^c2: v es la clave con la
     * que corre la función llamadora, derivable de sus propios
     * llamadores (clave = arg1 ^ arg2). Se elige la clave que da un
     * primer argumento chico (selector de rama); la verificación con
     * vectores decide si la elección fue correcta.
     */
    private static int[] deriveArgs(String js, String callerName, int c1, int c2) {
        Pattern p = Pattern.compile("(?<![A-Za-z0-9_$.])" + Pattern.quote(callerName)
                + "\\(\\s*(\\d+(?:[eE]\\d+)?|" + IDENT + "\\s*\\^\\s*\\d+(?:[eE]\\d+)?)"
                + "\\s*,\\s*(\\d+(?:[eE]\\d+)?|" + IDENT + "\\s*\\^\\s*\\d+(?:[eE]\\d+)?)"
                + "\\s*[,)]");
        Matcher m = p.matcher(js);
        int[] best = null;
        while (m.find()) {
            int[] a = constVar(m.group(1)), b = constVar(m.group(2));
            if (a == null || b == null || a[1] != b[1]) continue;
            int claveLlamador = a[0] ^ b[0];
            int argA = claveLlamador ^ c1;
            int argB = claveLlamador ^ c2;
            if (argA >= 0 && argA < 512 && (best == null || argA < best[0]))
                best = new int[]{argA, argB};
        }
        return best;
    }

    /** Definición extraíble de un nombre en el reproductor, o null. */
    static String findDefinition(String js, String name) {
        String q = Pattern.quote(name);
        String[] patterns = {
            "(?:var\\s+)?" + q + "\\s*=\\s*function\\s*\\(",
            "g\\." + q + "\\s*=\\s*function\\s*\\(",
            "function\\s+" + q + "\\s*\\(",
            "(?:var\\s+)?" + q + "\\s*=",
            "g\\." + q + "\\s*="
        };
        for (String pat : patterns) {
            Matcher m = Pattern.compile(pat).matcher(js);
            if (!m.find()) continue;
            int start = m.start();
            int open = js.indexOf('{', m.start());
            int semi = js.indexOf(';', m.start());
            if (open >= 0 && (semi < 0 || open < semi || pat.contains("function"))) {
                Object[] body = balanced(js, open);
                if (body != null) return js.substring(start, (Integer) body[1]);
            }
            if (semi > 0) return js.substring(start, semi);
        }
        return null;
    }

    /**
     * Construye el cierre de n iterativamente en la WebView oculta:
     * ejecuta instrumentado, extrae el nombre que falta y repite.
     * Solo devuelve el cierre si verifica con vectores (largo -2,
     * determinista, sin prefijo de excepción, marca en el vector z).
     */
    private static String buildNClosure(Context ctx, String js, NHunt hunt) {
        List<String> table = parseTable(js);
        String tableText = tableText(js);
        if (table == null || tableText == null) return null;
        Map<String, String> defs = new LinkedHashMap<>();
        defs.put(hunt.funcName, hunt.funcText);
        String[] vectors = {"DKRYfmt07CJQ", "BMXit4DOZkv6FQb",
                "JOTYdinsx27AFKPUZejo", "zzzzzzzzzzzzzzzzzzzz"};
        for (int attempt = 0; attempt < 40; attempt++) {
            String code = closureCode(tableText, defs, hunt, table, true)
                    + "\n;JSON.stringify(" + jsonArray(vectors) + ".map(function(v){"
                    + "try{return String(" + hunt.funcName + "(" + hunt.argA + ","
                    + hunt.argB + ",v))}catch(e){return 'ERROR:'+e.name+':'+e.message}}));";
            List<String> console = new ArrayList<>();
            String out;
            try { out = JsRunner.eval(ctx, code, console); }
            catch (Exception e) { return null; }
            List<Object> results = out == null ? null : Json.arr(Json.parse(out));
            boolean clean = results != null && console.stream()
                    .noneMatch(l -> l.contains("ERRFN"));
            if (clean) {
                for (Object r : results)
                    if (String.valueOf(r).startsWith("ERROR:")) clean = false;
            }
            if (clean && verifyNVectors(ctx, tableText, defs, hunt, vectors))
                return closureCode(tableText, defs, hunt, table, false)
                        + "\nfunction transform(n){return " + hunt.funcName + "("
                        + hunt.argA + "," + hunt.argB + ",n);}";
            String missing = missingName(out, console);
            if (missing == null || defs.containsKey(missing)) return null;
            String def = findDefinition(js, missing);
            if (def == null) return null;
            defs.put(missing, def);
        }
        return null;
    }

    private static boolean verifyNVectors(Context ctx, String tableText,
            Map<String, String> defs, NHunt hunt, String[] vectors) {
        try {
            String code = closureCode(tableText, defs, hunt, null, false)
                    + "\n;JSON.stringify(" + jsonArray(vectors) + ".map(function(v){"
                    + "return String(" + hunt.funcName + "(" + hunt.argA + ","
                    + hunt.argB + ",v))}));";
            String first = JsRunner.eval(ctx, code);
            String second = JsRunner.eval(ctx, code);
            if (first == null || !first.equals(second)) return false;
            List<Object> r = Json.arr(Json.parse(first));
            if (r.size() != vectors.length) return false;
            for (int i = 0; i < vectors.length; i++) {
                String o = String.valueOf(r.get(i));
                if (o.length() != vectors[i].length() - 2) return false;
                if (o.startsWith(EXCEPTION_PREFIX)) return false;
            }
            return String.valueOf(r.get(3)).contains("udvxaB5");
        } catch (Exception e) { return false; }
    }

    private static String closureCode(String tableText, Map<String, String> defs,
                                      NHunt hunt, List<String> table,
                                      boolean instrument) {
        StringBuilder b = new StringBuilder("var g={C:[]};\n");
        b.append(tableText).append(";\n");
        for (Map.Entry<String, String> e : defs.entrySet()) {
            String text = e.getValue();
            if (instrument && e.getKey().equals(hunt.funcName) && table != null) {
                int iPrefix = idxOf(table, EXCEPTION_PREFIX);
                if (iPrefix >= 0) {
                    int xor = hunt.clave ^ iPrefix;
                    text = text.replaceFirst("=g\\.d\\[(" + IDENT + ")\\^" + xor + "\\]\\+",
                            "=(()=>{throw new Error('n-excepcion')})()+");
                }
            }
            b.append(text).append(";\n");
        }
        if (instrument) {
            for (String name : defs.keySet()) {
                if (name.equals(hunt.funcName)) continue;
                b.append("try{(function(){var o=").append(name).append(";")
                 .append(name).append("=function(){try{return o.apply(this,arguments)}")
                 .append("catch(e){console.log('ERRFN ").append(name)
                 .append("',e.name,e.message);throw e}}})()}catch(e){}\n");
            }
        }
        return b.toString();
    }

    private static String missingName(String out, List<String> console) {
        String all = (out == null ? "" : out) + "\n" + String.join("\n", console);
        Matcher m = Pattern.compile("ReferenceError[: ]+(" + IDENT + ") is not defined")
                .matcher(all);
        if (m.find()) return m.group(1);
        m = Pattern.compile("g\\.(" + IDENT + ") is not a function").matcher(all);
        if (m.find()) return m.group(1);
        m = Pattern.compile("(" + IDENT + ") is not defined").matcher(all);
        return m.find() ? m.group(1) : null;
    }

    private static String jsonArray(String[] values) {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < values.length; i++) {
            if (i > 0) b.append(",");
            b.append(q(values[i]));
        }
        return b.append("]").toString();
    }

    // ---------- ejecución JS en WebView oculta ----------
    static final class JsRunner {
        private static WebView webView;
        private static final Handler MAIN = new Handler(Looper.getMainLooper());
        private static volatile List<String> consoleSink;

        static String eval(Context ctx, String code) throws Exception {
            return eval(ctx, code, null);
        }

        static synchronized String eval(Context ctx, String code,
                                        List<String> console) throws Exception {
            ensureWebView(ctx);
            consoleSink = console;
            CountDownLatch latch = new CountDownLatch(1);
            String[] result = new String[1];
            String wrapped = "(function(){try{return String(eval("
                    + q(code) + "))}catch(e){return 'ERROR:'+e.name+':'+e.message}})()";
            MAIN.post(() -> webView.evaluateJavascript(wrapped, value -> {
                result[0] = decodeJsString(value);
                latch.countDown();
            }));
            if (!latch.await(20, TimeUnit.SECONDS))
                throw new Exception("la WebView del cazador no respondió");
            consoleSink = null;
            if (result[0] != null && result[0].startsWith("ERROR:"))
                throw new Exception("JS del cazador: " + result[0]);
            return result[0];
        }

        private static String decodeJsString(String value) {
            if (value == null || "null".equals(value)) return null;
            Object parsed = Json.parse(value);
            return parsed == null ? null : String.valueOf(parsed);
        }

        private static void ensureWebView(Context ctx) throws Exception {
            if (webView != null) return;
            CountDownLatch latch = new CountDownLatch(1);
            MAIN.post(() -> {
                webView = new WebView(ctx.getApplicationContext());
                webView.getSettings().setJavaScriptEnabled(true);
                webView.setWebChromeClient(new WebChromeClient() {
                    @Override public boolean onConsoleMessage(ConsoleMessage msg) {
                        List<String> sink = consoleSink;
                        if (sink != null) sink.add(msg.message());
                        return true;
                    }
                });
                webView.setWebViewClient(new WebViewClient() {
                    @Override public void onPageFinished(WebView view, String url) {
                        latch.countDown();
                    }
                });
                webView.loadDataWithBaseURL("about:blank", "<html></html>",
                        "text/html", "UTF-8", null);
            });
            if (!latch.await(15, TimeUnit.SECONDS))
                throw new Exception("la WebView del cazador no arrancó");
        }
    }
}
