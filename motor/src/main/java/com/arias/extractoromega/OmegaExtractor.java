package com.arias.extractoromega;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Base64;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * extractorOMEGA — extractor propio, escrito desde cero aprendiendo la
 * lógica pública de InnerTube (la API interna de YouTube Music). Sin código
 * de NewPipe/Metrolist, sin cuenta, sin Premium, solo contenido público.
 *
 * Refuerzos 0.1: audio multi-cliente adaptativo (aprende qué cliente
 * funciona y enfría los bloqueados), reintentos con espera creciente,
 * continuación de búsqueda/playlist/radio, artista por secciones,
 * calidad elegible (AAC/Opus/ahorro), letras, podcasts/en vivo y
 * configuración de clientes importable con validación.
 *
 * Refuerzo 0.5: búsqueda «Todo» mezclada y ordenada (searchAll, con
 * OmegaSearch), videos con filtro real, corrección de consultas mal
 * escritas, más rutas de audio en tiers bajos (nunca por delante de
 * VISIONOS/ANDROID/IOS), detección honesta de signatureCipher/n-param
 * («requiere descifrado», sin fingir que suena), healthCheck por ruta y
 * validación estricta de la config importable.
 *
 * Refuerzo 2026-12-27 (solo extractor, sin compilar APK): descifrado
 * enchufable (solver JS de la app o parser propio de operaciones en
 * OmegaSignature, sin ejecutar JS remoto), detección SABR/PO token
 * con PoTokenProvider opcional, ruta IOS_PRODUCER probada en vivo,
 * refresco de versión WEB_REMIX/visitorData persistido, config
 * remota firmada ECDSA P-256, cortacircuitos anti-429/anti-bot,
 * preferencia por enlaces verificados más allá de 1 MB, cachés con
 * límite/caducidad, resultado por intento (sin estado compartido),
 * deduplicación de resoluciones simultáneas, carrera con ventaja
 * (~700 ms), formato fino (pista original/doblada, loudness,
 * contentLength), songInfo, letras con respaldo de subtítulos,
 * métricas por ruta y gzip en el transporte.
 */
public final class OmegaExtractor {

    public static final class Item {
        public String type;      // song | video | album | artist | playlist | podcast | episode
        public String id;        // videoId si es canción/video/episodio
        public String browseId;  // álbum/artista/playlist/podcast
        public String title = "";
        public String subtitle = "";
        public String duration = "";
        public String thumb = "";
        public String section = "";
        public boolean explicit;
        public boolean live;

        public String key() { return type + ":" + (id != null ? id : browseId); }
        public boolean playable() { return id != null && !id.isEmpty(); }
        @Override public String toString() { return type + " | " + title + " | " + subtitle; }
    }

    public static final class Section {
        public String title = "";
        public List<Item> items = new ArrayList<>();
    }

    public static final class Page {
        public String title = "";
        public String subtitle = "";
        public String thumb = "";
        public List<Item> items = new ArrayList<>();
        public List<Section> sections = new ArrayList<>();
        public String continuation; // token para cargar más, o null
    }

    public enum Quality { AUTO, AAC, OPUS, SAVER }

    public static final class Audio {
        public String url;
        public String client;
        public String userAgent = "";
        public String mime;
        public long bitrate;
        public int itag;
        public boolean live;
        public long expiresAtMs; // 0 si no se sabe
        public long contentLength;
        public long approxDurationMs;
        public int audioSampleRate;
        public int audioChannels;
        public double loudnessDb;
        public boolean hasLoudness;
        public String trackId = "";
        public String trackName = "";
        public String languageCode = "";
        public boolean defaultTrack;
        public boolean originalTrack;
        public boolean dubbedTrack;
        public boolean descriptiveTrack;
        public boolean deciphered;
        /** Manifiesto HLS de la misma respuesta (IOS_PRODUCER), o "". */
        public String hlsManifestUrl = "";
        /** Mecanismo de entrega: CLASSIC (enlace directo) u HLS. */
        public String mechanism = "CLASSIC";
        public int hlsItag;
        public boolean beyond1MbVerified;
        public boolean limitedBeyond1Mb;
        public boolean expired() {
            return expiresAtMs > 0 && System.currentTimeMillis() > expiresAtMs - 60_000L;
        }
    }

    public static final class Lyrics {
        public String text = "";
        public boolean synced;
        public String source = "";
        public List<String> timedLines = new ArrayList<>();
        public List<Long> timedStartMs = new ArrayList<>();
    }

    public interface Diag { void log(String line); }

    /** Solver JS enchufable (WebView/Rhino en la app): firma + n.
     *  El extractor no ejecuta JS remoto por su cuenta. */
    public interface JsChallengeSolver {
        String decipherSignature(String signature) throws Exception;
        String transformN(String n) throws Exception;
    }

    /** PO token opcional que la app entrega por video/cliente. */
    public interface PoTokenProvider {
        String poToken(String videoId, String clientName) throws Exception;
    }

    /** GET de texto inyectable para pruebas sin red. */
    public interface HttpTextFetcher {
        String get(String url) throws Exception;
    }

    /** Sonda de rango inyectable para pruebas sin red. */
    public interface RangeProbe {
        int probe(String url, String userAgent, long from, int bytes) throws Exception;
    }

    /** Error HTTP con código y Retry-After, sin romper Transport. */
    public static final class HttpException extends Exception {
        public final int code;
        public final long retryAfterMs;
        public HttpException(int code, long retryAfterMs) {
            super("HTTP " + code);
            this.code = code;
            this.retryAfterMs = retryAfterMs;
        }
    }

    /** Metadatos ricos de una canción/video. */
    public static final class SongInfo {
        public String videoId = "";
        public String title = "";
        public String author = "";
        public String channelId = "";
        public long durationSeconds;
        public String description = "";
        public String album = "";
        public String albumBrowseId = "";
        public String artistBrowseId = "";
        public String lyricsBrowseId = "";
        public String thumb = "";
        public boolean live;
        public List<String> chapterTitles = new ArrayList<>();
        public List<Long> chapterStartMs = new ArrayList<>();
    }

    /** Fallo al resolver audio: distingue red caída de canción/rutas muertas. */
    public static final class AudioResolveException extends Exception {
        public final boolean networkFailure;
        public final List<String> attempts;
        AudioResolveException(String message, boolean networkFailure, List<String> attempts) {
            super(message);
            this.networkFailure = networkFailure;
            this.attempts = attempts;
        }
    }

    /** "3:45" o "1:02:03" a segundos; 0 si no se sabe. */
    public static int parseDurationSeconds(String duration) {
        if (duration == null) return 0;
        String d = duration.trim();
        if (!d.matches("[0-9]+(:[0-9]{1,2}){1,2}")) return 0;
        int total = 0;
        for (String part : d.split(":")) total = total * 60 + Integer.parseInt(part);
        return total;
    }

    public static boolean isNetworkError(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String n = t.getClass().getSimpleName();
            if (n.contains("UnknownHost") || n.contains("Connect")
                    || n.contains("SocketTimeout") || n.contains("NoRouteToHost")
                    || n.contains("SSL")) return true;
            String m = String.valueOf(t.getMessage()).toLowerCase();
            if (m.contains("unable to resolve host") || m.contains("failed to connect")
                    || m.contains("network is unreachable") || m.contains("timeout")
                    || m.contains("timed out")) return true;
        }
        return false;
    }
    /** Persistencia simple (SharedPreferences en la app, archivo en pruebas). */
    public interface StateStore { String load(); void save(String state); }
    /** Transporte HTTP inyectable para simular fallos en pruebas. */
    public interface Transport {
        String post(String url, String body, Map<String, String> headers) throws Exception;
    }

    private static final String MUSIC = "https://music.youtube.com/youtubei/v1/";
    private static final String YT = "https://www.youtube.com/youtubei/v1/";
    private static final String UA_WEB =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private volatile String webRemixVersion = "1.20241202.01.00";

    private volatile String visitorData;
    private static final int SEARCH_CACHE_MAX = 64;
    private static final long SEARCH_CACHE_TTL_MS = 10 * 60_000L;
    private static final int AUDIO_CACHE_MAX = 128;
    private static final long AUDIO_CACHE_TTL_MS = 30 * 60_000L;
    private final Map<String, Page> searchCache =
            new LinkedHashMap<String, Page>(64, 0.75f, true);
    private final Map<String, Long> searchCacheAt = new LinkedHashMap<>();
    private final Map<String, Audio> audioCache =
            new LinkedHashMap<String, Audio>(64, 0.75f, true);
    private final Map<String, Long> audioCacheAt = new LinkedHashMap<>();
    private final Map<String, Future<Audio>> inFlight = new ConcurrentHashMap<>();
    private volatile Transport transport = new HttpTransport();
    private volatile StateStore stateStore;
    private volatile int configVersion = 1;
    /** JSON de la última config aplicada, para recargarla al iniciar. */
    private volatile String appliedConfig;
    private List<Client> configuredClients;
    private volatile JsChallengeSolver jsSolver;
    private volatile PoTokenProvider poTokenProvider;
    private volatile String signaturePlayerJs;
    private volatile RangeProbe rangeProbe;
    private volatile HttpTextFetcher textFetcher;
    private volatile long circuitOpenUntil;
    /** Por qué se abrió el circuito: "429" | "anti-bot-buenas" | "". */
    private volatile String circuitReason = "";
    /** OMEGA ROUTER: selector CLASSIC/HLS por salud (2026-12-29). */
    private final OmegaRouter router = new OmegaRouter();
    private volatile OmegaHls hlsClient = new OmegaHls();
    private volatile long lastWebRefreshAt;
    /** "cambio" | "sin-cambio" | "fallo" | "" (sin intento todavía). */
    private volatile String lastWebRefreshResult = "";
    // Candado propio: el refresco descarga por red y no debe retener
    // el monitor del extractor, que audioClients() necesita para
    // resolver audio; refrescar nunca debe frenar la reproducción.
    private final Object webRefreshLock = new Object();
    private final Random jitterRandom = new Random();

    public void setJsChallengeSolver(JsChallengeSolver s) { jsSolver = s; }
    public void setPoTokenProvider(PoTokenProvider p) { poTokenProvider = p; }
    public void setSignaturePlayerJs(String js) { signaturePlayerJs = js; }
    public void setRangeProbe(RangeProbe p) { rangeProbe = p; }
    public void setHttpTextFetcher(HttpTextFetcher f) { textFetcher = f; }
    public String webRemixVersion() { return webRemixVersion; }
    /** Cuándo fue el último intento de refresco web (0 = nunca). */
    public long lastWebRefreshAt() { return lastWebRefreshAt; }
    /** Resultado del último intento: cambio/sin-cambio/fallo o "". */
    public String lastWebRefreshResult() { return lastWebRefreshResult; }
    public boolean circuitOpen() {
        return circuitOpenUntil > System.currentTimeMillis();
    }
    public String circuitReason() { return circuitOpen() ? circuitReason : ""; }
    /** Router de entrega CLASSIC/HLS (pesos que aprenden en el equipo). */
    public OmegaRouter router() { return router; }
    /** Cliente HLS inyectable para pruebas sin red. */
    public void setHlsClient(OmegaHls h) { if (h != null) hlsClient = h; }

    public void setTransport(Transport t) { if (t != null) transport = t; }
    public void setStateStore(StateStore s) {
        stateStore = s;
        if (s != null) {
            try {
                String saved = s.load();
                if (saved != null && !saved.isEmpty()) restoreState(saved);
            } catch (Exception ignored) { }
        }
    }

    // ---------- contexto InnerTube ----------
    private String webRemixContext() {
        StringBuilder b = new StringBuilder();
        b.append("{\"client\":{\"clientName\":\"WEB_REMIX\",")
         .append("\"clientVersion\":\"").append(webRemixVersion)
         .append("\",\"hl\":\"es\",\"gl\":\"MX\",\"utcOffsetMinutes\":-360");
        if (visitorData != null) b.append(",\"visitorData\":\"").append(Json.esc(visitorData)).append("\"");
        b.append("}}");
        return b.toString();
    }

    private Map<String, String> webHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA_WEB);
        h.put("X-YouTube-Client-Name", "67");
        h.put("X-YouTube-Client-Version", webRemixVersion);
        h.put("Origin", "https://music.youtube.com");
        h.put("Referer", "https://music.youtube.com/");
        if (visitorData != null) h.put("X-Goog-Visitor-Id", visitorData);
        return h;
    }

    private static final class HttpTransport implements Transport {
        public String post(String url, String body, Map<String, String> headers) throws Exception {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setRequestMethod("POST");
                c.setConnectTimeout(12000);
                c.setReadTimeout(20000);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty("Accept-Language", "es-MX,es;q=0.9");
                c.setRequestProperty("Accept-Encoding", "gzip");
                if (headers != null) for (Map.Entry<String, String> e : headers.entrySet())
                    c.setRequestProperty(e.getKey(), e.getValue());
                byte[] data = body.getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(data.length);
                try (OutputStream os = c.getOutputStream()) { os.write(data); }
                int code = c.getResponseCode();
                InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
                String text = readAll(maybeGzip(c, in));
                if (code < 200 || code >= 300)
                    throw new HttpException(code, parseRetryAfter(c.getHeaderField("Retry-After")));
                return text;
            } finally { if (c != null) c.disconnect(); }
        }
    }

    private static InputStream maybeGzip(HttpURLConnection c, InputStream in) throws Exception {
        if (in == null) return null;
        String enc = c.getContentEncoding();
        if (enc != null && enc.toLowerCase().contains("gzip"))
            return new GZIPInputStream(in);
        return in;
    }

    /** Retry-After en segundos o fecha HTTP; 0 si no viene/no se entiende. */
    public static long parseRetryAfter(String value) {
        if (value == null) return 0;
        String v = value.trim();
        try { return Math.max(0, Long.parseLong(v)) * 1000L; }
        catch (Exception ignored) { }
        try {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(
                    "EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US);
            long at = f.parse(v).getTime();
            return Math.max(0, at - System.currentTimeMillis());
        } catch (Exception ignored) { return 0; }
    }

    /** GET con gzip y límite de tamaño (refresco web, subtítulos, config). */
    private String httpGet(String url, Map<String, String> headers, int maxBytes)
            throws Exception {
        HttpTextFetcher fetcher = textFetcher;
        if (fetcher != null) {
            String text = fetcher.get(url);
            if (text != null && text.length() > maxBytes)
                throw new IllegalStateException("Respuesta demasiado grande");
            return text == null ? "" : text;
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(20000);
            c.setRequestProperty("Accept-Language", "es-MX,es;q=0.9");
            c.setRequestProperty("Accept-Encoding", "gzip");
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet())
                c.setRequestProperty(e.getKey(), e.getValue());
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            byte[] bytes = readLimited(maybeGzip(c, in), maxBytes);
            if (code < 200 || code >= 300)
                throw new HttpException(code, parseRetryAfter(c.getHeaderField("Retry-After")));
            return new String(bytes, StandardCharsets.UTF_8);
        } finally { if (c != null) c.disconnect(); }
    }

    private static byte[] readLimited(InputStream in, int maxBytes) throws Exception {
        if (in == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        try (InputStream is = in) {
            while ((n = is.read(buf)) > 0) {
                if (out.size() + n > maxBytes)
                    throw new IllegalStateException("Respuesta demasiado grande (>"
                            + maxBytes + " bytes)");
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    /**
     * POST con reintentos, espera creciente con jitter y respeto a
     * Retry-After. Un 429 abre el cortacircuitos global y no se
     * reintenta a lo loco: quemar la IP sale más caro que esperar.
     */
    private Object post(String url, String body, Map<String, String> headers) throws Exception {
        Exception last = null;
        long[] waits = {0, 500, 1500, 3500};
        for (int attempt = 0; attempt < waits.length; attempt++) {
            if (waits[attempt] > 0) {
                long jitter = jitterRandom.nextInt(250);
                Thread.sleep(waits[attempt] + jitter);
            }
            try {
                String text = transport.post(url, body, headers);
                Object parsed = Json.parse(text);
                String vd = Json.str(Json.path(parsed, "responseContext", "visitorData"));
                if (vd != null && !vd.isEmpty()) visitorData = vd;
                return parsed;
            } catch (Exception e) {
                last = e;
                int code = httpCodeOf(e);
                if (code == 429) {
                    long retry = retryAfterOf(e);
                    openCircuit(Math.max(retry, 60_000L), "429");
                    break;
                }
                boolean transientErr = !(code >= 400 && code < 500);
                if (!transientErr) break;
                long retry = retryAfterOf(e);
                if (retry > 0 && attempt + 1 < waits.length)
                    waits[attempt + 1] = Math.min(Math.max(waits[attempt + 1], retry), 10_000L);
            }
        }
        throw last != null ? last : new IllegalStateException("sin respuesta");
    }

    static int httpCodeOf(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof HttpException) return ((HttpException) t).code;
            String m = String.valueOf(t.getMessage());
            if (m.startsWith("HTTP ")) {
                try { return Integer.parseInt(m.substring(5).trim().split(" ")[0]); }
                catch (Exception ignored) { }
            }
        }
        return 0;
    }

    static long retryAfterOf(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause())
            if (t instanceof HttpException) return ((HttpException) t).retryAfterMs;
        return 0;
    }

    private void openCircuit(long ms) { openCircuit(ms, "429"); }

    private void openCircuit(long ms, String reason) {
        long until = System.currentTimeMillis() + Math.max(ms, 1000L);
        if (until > circuitOpenUntil) {
            circuitOpenUntil = until;
            circuitReason = reason == null ? "" : reason;
        }
    }

    /** Rutas que entregan completo: su anti-bot sí cuenta para el circuito. */
    static boolean isGoodClient(String label) {
        return "VISIONOS".equals(label) || "IOS_PRODUCER".equals(label)
                || "ANDROID".equals(label) || "IOS".equals(label);
    }

    /**
     * Anti-bot en una ruta: las extra malas solo se enfrían a sí mismas
     * (recordClient ya lo hizo) y NO abren el circuito global ni bloquean
     * las buenas. Solo 3 anti-bot de rutas buenas (o un 429 real) abren.
     */
    private void noteBotBlocked(Client c, ResolveState st) {
        if (!isGoodClient(c.label)) {
            st.attempts.add(c.label + ": ruta extra anti-bot, enfriada sola; "
                    + "no bloquea las rutas buenas");
            return;
        }
        st.botCount++;
        if (st.botCount >= 3) {
            openCircuit(5 * 60_000L, "anti-bot-buenas");
            st.attempts.add("cortacircuitos: 3 rutas buenas anti-bot seguidas, "
                    + "se deja de probar en esta resolución");
            st.stop = true;
        }
    }

    // ---------- refresco de contexto web ----------
    /**
     * Refresca versión WEB_REMIX y visitorData desde music.youtube.com
     * con parseo defensivo y throttle de 6 h (salvo force). Si falla,
     * se queda lo actual: nunca rompe la búsqueda por refrescar.
     * Devuelve true si algo cambió. El intento y su resultado
     * (cambio/sin-cambio/fallo) se persisten siempre, para que el
     * throttle sobreviva a que el proceso muera y el diagnóstico
     * pueda decir cuándo se intentó por última vez. Un intento
     * frenado por el throttle no cuenta como intento nuevo.
     */
    public boolean refreshWebContext(boolean force) {
      synchronized (webRefreshLock) {
        long now = System.currentTimeMillis();
        if (!force && lastWebRefreshAt > 0
                && now - lastWebRefreshAt < 6 * 3600_000L) return false;
        lastWebRefreshAt = now;
        try {
            Map<String, String> h = new LinkedHashMap<>();
            h.put("User-Agent", UA_WEB);
            String html = httpGet("https://music.youtube.com/", h, 2_000_000);
            String[] parsed = parseWebContext(html);
            boolean changed = false;
            if (parsed[0] == null) {
                // Respondió pero sin versión legible: para la versión
                // web es un fallo; se queda la actual.
                lastWebRefreshResult = "fallo";
            } else if (!parsed[0].equals(webRemixVersion)) {
                webRemixVersion = parsed[0];
                changed = true;
                lastWebRefreshResult = "cambio";
            } else {
                lastWebRefreshResult = "sin-cambio";
            }
            if (parsed[1] != null && !parsed[1].equals(visitorData)) {
                visitorData = parsed[1];
                changed = true;
            }
            persistState();
            return changed;
        } catch (Exception ignored) {
            lastWebRefreshResult = "fallo";
            persistState();
            return false;
        }
      }
    }

    /** [versión WEB_REMIX, visitorData] desde el HTML, o nulls. */
    public static String[] parseWebContext(String html) {
        String[] out = new String[2];
        if (html == null) return out;
        Matcher m = Pattern.compile(
                "\"INNERTUBE_CLIENT_VERSION\"\s*:\s*\"(1\\.[0-9.]+)\"").matcher(html);
        if (m.find()) out[0] = m.group(1);
        if (out[0] == null) {
            m = Pattern.compile(
                    "\"clientName\"\s*:\s*\"WEB_REMIX\"[^}]{0,200}?"
                            + "\"clientVersion\"\s*:\s*\"(1\\.[0-9.]+)\"").matcher(html);
            if (m.find()) out[0] = m.group(1);
        }
        m = Pattern.compile("\"visitorData\"\s*:\s*\"([^\"]{10,200})\"").matcher(html);
        if (m.find()) out[1] = m.group(1);
        if (out[1] == null) {
            m = Pattern.compile("\"VISITOR_DATA\"\s*:\s*\"([^\"]{10,200})\"").matcher(html);
            if (m.find()) out[1] = m.group(1);
        }
        return out;
    }

    // ---------- cachés con límite/caducidad ----------
    private Page searchCacheGet(String key) {
        synchronized (searchCache) {
            Page p = searchCache.get(key);
            Long at = searchCacheAt.get(key);
            if (p == null || at == null
                    || System.currentTimeMillis() - at > SEARCH_CACHE_TTL_MS) {
                searchCache.remove(key);
                searchCacheAt.remove(key);
                return null;
            }
            return p;
        }
    }

    private void searchCachePut(String key, Page p) {
        synchronized (searchCache) {
            searchCache.put(key, p);
            searchCacheAt.put(key, System.currentTimeMillis());
            while (searchCache.size() > SEARCH_CACHE_MAX) {
                String eldest = searchCache.keySet().iterator().next();
                searchCache.remove(eldest);
                searchCacheAt.remove(eldest);
            }
        }
    }

    private Audio audioCacheGet(String key) {
        synchronized (audioCache) {
            Audio a = audioCache.get(key);
            Long at = audioCacheAt.get(key);
            if (a == null || at == null || a.expired()
                    || System.currentTimeMillis() - at > AUDIO_CACHE_TTL_MS) {
                audioCache.remove(key);
                audioCacheAt.remove(key);
                return null;
            }
            return a;
        }
    }

    private void audioCachePut(String key, Audio a) {
        synchronized (audioCache) {
            audioCache.put(key, a);
            audioCacheAt.put(key, System.currentTimeMillis());
            while (audioCache.size() > AUDIO_CACHE_MAX) {
                String eldest = audioCache.keySet().iterator().next();
                audioCache.remove(eldest);
                audioCacheAt.remove(eldest);
            }
        }
    }

    public int searchCacheSizeForTest() {
        synchronized (searchCache) { return searchCache.size(); }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        StringBuilder b = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) > 0) b.append(buf, 0, n);
        }
        return b.toString();
    }

    // ---------- búsqueda ----------
    private static String filterParams(String filter) {
        if (filter == null) return null;
        switch (filter) {
            case "song":     return "EgWKAQIIAWoMEAMQBBAJEAoQBRAV";
            case "album":    return "EgWKAQIYAWoMEAMQBBAJEAoQBRAV";
            case "artist":   return "EgWKAQIgAWoMEAMQBBAJEAoQBRAV";
            case "playlist": return "EgWKAQIoAWoMEAMQBBAJEAoQBRAV";
            case "video":    return "EgWKAQIQAWoMEAMQBBAJEAoQBRAV";
            case "podcast":  return "EgWKAQJQAWoMEAMQBBAJEAoQBRAV";
            case "episode":  return "EgWKAQJIAWoMEAMQBBAJEAoQBRAV";
            default: return null;
        }
    }

    public Page searchPage(String query, String filter) throws Exception {
        String cacheKey = filter + "|" + query.toLowerCase().trim();
        Page cached = searchCacheGet(cacheKey);
        if (cached != null) return cached;
        StringBuilder body = new StringBuilder();
        body.append("{\"context\":").append(webRemixContext())
            .append(",\"query\":\"").append(Json.esc(query)).append("\"");
        String params = filterParams(filter);
        if (params != null) body.append(",\"params\":\"").append(params).append("\"");
        body.append("}");
        Object resp = post(MUSIC + "search?prettyPrint=false", body.toString(), webHeaders());
        Page p = pageFrom(resp, filter);
        searchCachePut(cacheKey, p);
        return p;
    }

    public List<Item> search(String query, String filter) throws Exception {
        return searchPage(query, filter).items;
    }

    /** Más resultados de búsqueda usando el token de continuación. */
    public Page searchMore(String continuation, String filter) throws Exception {
        String body = "{\"context\":" + webRemixContext()
                + ",\"continuation\":\"" + Json.esc(continuation) + "\"}";
        Object resp = post(MUSIC + "search?prettyPrint=false", body, webHeaders());
        return pageFrom(resp, filter);
    }

    public List<String> suggestions(String input) throws Exception {
        String body = "{\"context\":" + webRemixContext()
                + ",\"input\":\"" + Json.esc(input) + "\"}";
        Object resp = post(MUSIC + "music/get_search_suggestions?prettyPrint=false",
                body, webHeaders());
        List<String> out = new ArrayList<>();
        List<Object> found = new ArrayList<>();
        Json.findAll(resp, "searchSuggestionRenderer", found);
        for (Object r : found) {
            String t = Json.runsText(Json.get(r, "suggestion"));
            if (!t.isEmpty() && !out.contains(t)) out.add(t);
        }
        return out;
    }

    // ---------- inicio / explorar / abrir ----------
    public Page browse(String browseId) throws Exception {
        String body = "{\"context\":" + webRemixContext()
                + ",\"browseId\":\"" + Json.esc(browseId) + "\"}";
        Object resp = post(MUSIC + "browse?prettyPrint=false", body, webHeaders());
        Page p = pageFrom(resp, null);
        for (String header : new String[]{"musicImmersiveHeaderRenderer",
                "musicDetailHeaderRenderer", "musicVisualHeaderRenderer",
                "musicResponsiveHeaderRenderer", "musicHeaderRenderer"}) {
            Object h = Json.findFirst(resp, header);
            if (h != null) {
                String t = Json.runsText(Json.get(h, "title"));
                if (!t.isEmpty()) {
                    p.title = t;
                    p.subtitle = Json.runsText(Json.get(h, "subtitle"));
                    if (p.subtitle.isEmpty())
                        p.subtitle = Json.runsText(Json.get(h, "straplineTextOne"));
                    p.thumb = bestThumb(Json.path(h, "thumbnail", "musicThumbnailRenderer",
                            "thumbnail", "thumbnails"));
                    if (p.thumb.isEmpty())
                        p.thumb = bestThumb(Json.path(h, "foregroundThumbnail",
                                "musicThumbnailRenderer", "thumbnail", "thumbnails"));
                    break;
                }
            }
        }
        return p;
    }

    public Page browseMore(String continuation) throws Exception {
        String body = "{\"context\":" + webRemixContext()
                + ",\"continuation\":\"" + Json.esc(continuation) + "\"}";
        Object resp = post(MUSIC + "browse?prettyPrint=false", body, webHeaders());
        return pageFrom(resp, null);
    }

    /** Playlist completa siguiendo continuaciones hasta agotar o llegar al tope. */
    public Page browseAll(String browseId, int maxItems) throws Exception {
        Page all = browse(browseId);
        Set<String> seen = new HashSet<>();
        for (Item it : all.items) seen.add(it.key());
        int guard = 0;
        while (all.continuation != null && all.items.size() < maxItems && guard++ < 20) {
            Page more = browseMore(all.continuation);
            int added = 0;
            for (Item it : more.items) if (seen.add(it.key())) { all.items.add(it); added++; }
            all.continuation = more.continuation;
            if (added == 0) break;
        }
        return all;
    }

    public Page home() throws Exception {
        Page p = browse("FEmusic_home");
        if (p.items.isEmpty()) p = browse("FEmusic_explore");
        if (p.title.isEmpty()) p.title = "Inicio";
        return p;
    }

    public Page explore() throws Exception {
        Page p = browse("FEmusic_explore");
        if (p.title.isEmpty()) p.title = "Explorar";
        return p;
    }

    public Page podcastsHome() throws Exception {
        Page p = browse("FEmusic_podcasts");
        if (p.title.isEmpty()) p.title = "Podcasts";
        return p;
    }

    /** Podcasts: el filtro dedicado no responde; se busca sin filtro y se filtra aquí. */
    public Page searchPodcasts(String query) throws Exception {
        Page p = searchPage(query, "podcast");
        p.items.removeIf(it -> !"podcast".equals(it.type) && !"episode".equals(it.type));
        if (p.items.isEmpty()) {
            Page home = podcastsHome();
            String q = query.toLowerCase();
            home.items.removeIf(it -> !it.title.toLowerCase().contains(q)
                    && !it.subtitle.toLowerCase().contains(q));
            if (!home.items.isEmpty()) return home;
            return podcastsHome();
        }
        return p;
    }

    /**
     * Búsqueda «Todo»: mezcla sin filtro + filtros clave (canciones,
     * álbumes, artistas, videos, playlists, podcasts) en paralelo con
     * tope de hilos, tolerante a fallos parciales: si un filtro cae, los
     * demás siguen; solo si todo falla se propaga el error. El resultado
     * va ordenado por relevancia con OmegaSearch.rankAndDedupe (lo mejor
     * arriba, versiones junto a la principal) en {@code items}; las
     * {@code sections} agrupan ese mismo orden por tipo por si la interfaz
     * quiere pintarlas separadas. No muta las páginas cacheadas.
     */
    public Page searchAll(String query) throws Exception {
        final String[] filters = {null, "song", "album", "artist", "video",
                "playlist", "podcast"};
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Page>> futures = new ArrayList<>();
            for (final String filter : filters) {
                futures.add(pool.submit(() -> searchPage(query, filter)));
            }
            List<Item> merged = new ArrayList<>();
            Exception firstError = null;
            int ok = 0;
            String continuation = null;
            for (int i = 0; i < futures.size(); i++) {
                try {
                    Page p = futures.get(i).get();
                    ok++;
                    merged.addAll(p.items);
                    if (filters[i] == null) continuation = p.continuation;
                } catch (Exception e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    if (firstError == null)
                        firstError = cause instanceof Exception
                                ? (Exception) cause : new Exception(cause);
                }
            }
            if (ok == 0) throw firstError != null ? firstError
                    : new IllegalStateException("La búsqueda no respondió.");
            Page out = new Page();
            out.title = "Todo";
            out.continuation = continuation;
            List<Item> ranked = OmegaSearch.rankAndDedupe(query, merged);
            if (ranked.size() > 100) ranked = new ArrayList<>(ranked.subList(0, 100));
            out.items = ranked;
            String[][] groups = {{"song", "Canciones"}, {"album", "Álbumes"},
                    {"artist", "Artistas"}, {"video", "Videos"},
                    {"playlist", "Playlists"}, {"podcast", "Podcasts"},
                    {"episode", "Episodios"}};
            for (String[] g : groups) {
                Section s = new Section();
                s.title = g[1];
                for (Item it : ranked) if (g[0].equals(it.type)) s.items.add(it);
                if (!s.items.isEmpty()) out.sections.add(s);
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Corrección sugerida para una consulta mal escrita («mic session
     * janheration» → «Mic Sessions Jahneration»), combinando las
     * sugerencias del buscador con títulos/artistas de los resultados ya
     * obtenidos. Tolerante a fallos: si la red de sugerencias cae, usa
     * solo los resultados; si no hay corrección clara devuelve null.
     * Nunca corrige una consulta exacta ni un enlace pegado.
     */
    public String correctionSuggestion(String query, Page results) {
        if (query == null || query.trim().isEmpty()) return null;
        if (OmegaSearch.parseLink(query) != null) return null;
        List<String> candidates = new ArrayList<>();
        try {
            candidates.addAll(suggestions(query));
        } catch (Exception ignored) { /* se sigue con los resultados */ }
        if (results != null && results.items != null) {
            int limit = Math.min(results.items.size(), 15);
            for (int i = 0; i < limit; i++) {
                Item it = results.items.get(i);
                if (it == null) continue;
                String artist = OmegaSearch.artistOf(it);
                if (!artist.isEmpty() && it.title != null && !it.title.isEmpty())
                    candidates.add(it.title + " " + artist);
                if (it.title != null && !it.title.isEmpty()) candidates.add(it.title);
                if (!artist.isEmpty()) candidates.add(artist);
            }
        }
        return OmegaSearch.correctionFor(query, candidates);
    }

    /**
     * Videos/en vivo con el filtro de video real; si viene vacío o falla,
     * respaldo a la búsqueda sin filtro quedándose con videos y directos.
     * Devuelve una página nueva ordenada, sin mutar la cacheada.
     */
    public Page searchVideos(String query) throws Exception {
        List<Item> videos = new ArrayList<>();
        Exception filterError = null;
        try {
            for (Item it : searchPage(query, "video").items)
                if ("video".equals(it.type) || it.live) videos.add(it);
        } catch (Exception e) {
            filterError = e;
        }
        if (videos.isEmpty()) {
            try {
                for (Item it : searchPage(query, null).items)
                    if ("video".equals(it.type) || it.live) videos.add(it);
            } catch (Exception e) {
                if (filterError != null) throw e;
                // El filtro respondió (vacío) y el respaldo cayó: se
                // devuelve vacío en vez de esconder un resultado válido.
            }
        }
        Page out = new Page();
        out.title = "Videos";
        out.items = OmegaSearch.rankAndDedupe(query, videos);
        return out;
    }

    // ---------- radio / cola ----------
    public Page radioPage(String videoId) throws Exception {
        String body = "{\"context\":" + webRemixContext()
                + ",\"videoId\":\"" + Json.esc(videoId) + "\""
                + ",\"playlistId\":\"RDAMVM" + Json.esc(videoId) + "\""
                + ",\"isAudioOnly\":true}";
        Object resp = post(MUSIC + "next?prettyPrint=false", body, webHeaders());
        return radioFrom(resp);
    }

    public Page radioMore(String continuation) throws Exception {
        String body = "{\"context\":" + webRemixContext()
                + ",\"continuation\":\"" + Json.esc(continuation) + "\""
                + ",\"isAudioOnly\":true}";
        Object resp = post(MUSIC + "next?prettyPrint=false", body, webHeaders());
        return radioFrom(resp);
    }

    public List<Item> radio(String videoId) throws Exception {
        return radioPage(videoId).items;
    }

    /** Radio larga: sigue continuaciones y quita repetidas. */
    public List<Item> radioLong(String videoId, int target) throws Exception {
        Page p = radioPage(videoId);
        List<Item> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Item it : p.items) if (seen.add(it.key())) out.add(it);
        int guard = 0;
        while (out.size() < target && guard++ < 10) {
            if (p.continuation != null) {
                p = radioMore(p.continuation);
            } else if (!out.isEmpty()) {
                // Sin token de continuación: nueva radio sembrada desde la
                // última canción (así la cola no se acaba nunca).
                p = radioPage(out.get(out.size() - 1).id);
            } else break;
            int added = 0;
            for (Item it : p.items) if (seen.add(it.key())) { out.add(it); added++; }
            if (added == 0) break;
        }
        return out;
    }

    private Page radioFrom(Object resp) {
        Page p = new Page();
        p.title = "Radio";
        List<Object> found = new ArrayList<>();
        Json.findAll(resp, "playlistPanelVideoRenderer", found);
        Set<String> seen = new HashSet<>();
        for (Object r : found) {
            Item it = new Item();
            it.type = "song";
            it.id = Json.str(r, "videoId");
            it.title = Json.runsText(Json.get(r, "title"));
            it.subtitle = Json.runsText(Json.get(r, "longBylineText"));
            it.duration = extractDuration(it.subtitle);
            it.thumb = bestThumb(Json.path(r, "thumbnail", "thumbnails"));
            it.explicit = hasExplicitBadge(r);
            if (it.id != null && !it.title.isEmpty() && seen.add(it.key())) p.items.add(it);
        }
        p.continuation = extractContinuation(resp);
        return p;
    }

    // ---------- letras ----------
    /** Letras de YouTube: primero se pide la pestaña en next y luego su browse. */
    public Lyrics lyrics(String videoId) throws Exception {
        String body = "{\"context\":" + webRemixContext()
                + ",\"videoId\":\"" + Json.esc(videoId) + "\""
                + ",\"isAudioOnly\":true}";
        Object resp = post(MUSIC + "next?prettyPrint=false", body, webHeaders());
        String lyricsBrowseId = null;
        List<Object> browseIds = new ArrayList<>();
        Json.findAll(resp, "browseId", browseIds);
        for (Object b : browseIds) {
            String s = Json.str(b);
            if (s != null && s.startsWith("MPLYt")) { lyricsBrowseId = s; break; }
        }
        Lyrics out = new Lyrics();
        out.source = "YouTube";
        if (lyricsBrowseId == null) return captionLyrics(videoId, out);
        // Sincronizada: el mismo browseId con contexto ANDROID_MUSIC
        try {
            String ctx = "{\"client\":{\"clientName\":\"ANDROID_MUSIC\","
                    + "\"clientVersion\":\"7.27.52\",\"hl\":\"es\",\"gl\":\"MX\","
                    + "\"androidSdkVersion\":30,\"osName\":\"Android\",\"osVersion\":\"11\"}}";
            Map<String, String> h = new LinkedHashMap<>();
            h.put("User-Agent", "com.google.android.apps.youtube.music/7.27.52 (Linux; U; Android 11) gzip");
            h.put("X-YouTube-Client-Name", "21");
            h.put("X-YouTube-Client-Version", "7.27.52");
            String bt = "{\"context\":" + ctx + ",\"browseId\":\""
                    + Json.esc(lyricsBrowseId) + "\"}";
            Object timedPage = post(MUSIC + "browse?prettyPrint=false", bt, h);
            List<Object> timed = new ArrayList<>();
            Json.findAll(timedPage, "timedLyricsData", timed);
            StringBuilder sb = new StringBuilder();
            for (Object t : timed) {
                String line = Json.str(t, "lyricLine");
                if (line == null) continue;
                out.timedLines.add(line);
                String start = Json.str(Json.path(t, "cueRange", "startTimeMilliseconds"));
                long ms = 0;
                try { ms = Long.parseLong(start); } catch (Exception ignored) { }
                out.timedStartMs.add(ms);
                sb.append(line).append('\n');
            }
            if (!out.timedLines.isEmpty()) {
                out.text = sb.toString().trim();
                out.synced = true;
                return out;
            }
        } catch (Exception ignored) { /* cae a texto plano */ }
        String b2 = "{\"context\":" + webRemixContext()
                + ",\"browseId\":\"" + Json.esc(lyricsBrowseId) + "\"}";
        Object page = post(MUSIC + "browse?prettyPrint=false", b2, webHeaders());
        Object shelf = Json.findFirst(page, "musicDescriptionShelfRenderer");
        if (shelf != null) out.text = Json.runsText(Json.get(shelf, "description"));
        if (out.text.isEmpty()) {
            List<Object> timed = new ArrayList<>();
            Json.findAll(page, "timedLyricsData", timed);
            if (!timed.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (Object t : timed) {
                    String line = Json.str(t, "lyricLine");
                    if (line != null) sb.append(line).append('\n');
                }
                out.text = sb.toString().trim();
                out.synced = !out.text.isEmpty();
            }
        }
        if (out.text.isEmpty()) return captionLyrics(videoId, out);
        return out;
    }

    /**
     * Respaldo de letras: subtítulos del video (captionTracks json3),
     * eligiendo español > inglés > automática. Si tampoco hay, se
     * devuelve lo que traía {@code fallback} (vacío honesto).
     */
    private Lyrics captionLyrics(String videoId, Lyrics fallback) {
        try {
            Object track = null;
            for (String route : new String[]{"VISIONOS", "ANDROID",
                    "IOS_PRODUCER", "IOS"}) {
                try {
                    Object resp = playerResponseRaw(route, videoId);
                    List<Object> tracks = Json.arr(Json.path(resp, "captions",
                            "playerCaptionsTracklistRenderer", "captionTracks"));
                    track = chooseCaptionTrack(tracks);
                    if (track != null) break;
                } catch (Exception ignored) { }
                if (circuitOpen()) break;
            }
            if (track == null) return fallback;
            String base = Json.str(track, "baseUrl");
            if (base == null || base.isEmpty()) return fallback;
            String url = base + (base.contains("?") ? "&" : "?") + "fmt=json3";
            Map<String, String> h = new LinkedHashMap<>();
            h.put("User-Agent", UA_WEB);
            String json3 = httpGet(url, h, 1_000_000);
            Lyrics out = parseJson3Captions(json3);
            if (out.text.isEmpty()) return fallback;
            String lang = Json.str(track, "languageCode");
            out.source = "Subtítulos YouTube" + (lang == null ? "" : " (" + lang + ")");
            return out;
        } catch (Exception ignored) {
            return fallback;
        }
    }

    /** Elige pista: es manual > es auto > en manual > en auto > primera. */
    public static Object chooseCaptionTrack(List<Object> tracks) {
        if (tracks == null || tracks.isEmpty()) return null;
        Object best = null;
        int bestScore = -1;
        for (Object t : tracks) {
            String lang = Json.str(t, "languageCode");
            boolean auto = "asr".equals(Json.str(t, "kind"));
            int score = 0;
            if (lang != null && lang.startsWith("es")) score += 40;
            else if (lang != null && lang.startsWith("en")) score += 20;
            if (!auto) score += 10;
            if (score > bestScore) { bestScore = score; best = t; }
        }
        return best;
    }

    /** Parser json3 de subtítulos: eventos con segs y tiempos. */
    public static Lyrics parseJson3Captions(String json3) {
        Lyrics out = new Lyrics();
        out.source = "Subtítulos YouTube";
        if (json3 == null || json3.trim().isEmpty()) return out;
        Object root;
        try { root = Json.parse(json3); } catch (Exception e) { return out; }
        List<Object> events = Json.arr(Json.get(root, "events"));
        if (events == null) return out;
        StringBuilder sb = new StringBuilder();
        for (Object ev : events) {
            List<Object> segs = Json.arr(Json.get(ev, "segs"));
            if (segs == null) continue;
            StringBuilder line = new StringBuilder();
            for (Object seg : segs) {
                String t = Json.str(seg, "utf8");
                if (t != null) line.append(t);
            }
            String text = line.toString().replace("\n", " ").trim();
            if (text.isEmpty()) continue;
            Object start = Json.get(ev, "tStartMs");
            long ms = start instanceof Number ? ((Number) start).longValue() : 0;
            out.timedLines.add(text);
            out.timedStartMs.add(ms);
            sb.append(text).append('\n');
        }
        out.text = sb.toString().trim();
        out.synced = !out.timedLines.isEmpty();
        return out;
    }

    // ---------- metadatos ricos ----------
    /**
     * Metadatos de una canción: player (VISIONOS) para título/autor/
     * duración/descripción y next (WEB_REMIX) para álbum/artista/letra
     * y capítulos si vienen. Tolerante: si una mitad cae, devuelve la
     * otra en vez de fallar entero.
     */
    public SongInfo songInfo(String videoId) throws Exception {
        SongInfo info = new SongInfo();
        info.videoId = videoId;
        Exception firstError = null;
        try {
            Object player = playerResponseRaw("VISIONOS", videoId);
            parseSongInfoPlayer(info, player);
        } catch (Exception e) { firstError = e; }
        try {
            String body = "{\"context\":" + webRemixContext()
                    + ",\"videoId\":\"" + Json.esc(videoId) + "\""
                    + ",\"isAudioOnly\":true}";
            Object next = post(MUSIC + "next?prettyPrint=false", body, webHeaders());
            parseSongInfoNext(info, next);
        } catch (Exception e) {
            if (firstError == null) firstError = e;
        }
        if (info.title.isEmpty() && firstError != null) throw firstError;
        return info;
    }

    static void parseSongInfoPlayer(SongInfo info, Object resp) {
        if (resp == null) return;
        Object vd = Json.get(resp, "videoDetails");
        String title = Json.str(vd, "title");
        if (title != null) info.title = title;
        String author = Json.str(vd, "author");
        if (author != null) info.author = author;
        String channel = Json.str(vd, "channelId");
        if (channel != null) info.channelId = channel;
        String desc = Json.str(vd, "shortDescription");
        if (desc != null) info.description = desc;
        String len = Json.str(vd, "lengthSeconds");
        if (len != null) {
            try { info.durationSeconds = Long.parseLong(len); }
            catch (Exception ignored) { }
        }
        info.live = Boolean.TRUE.equals(Json.get(vd, "isLiveContent"))
                || Boolean.TRUE.equals(Json.get(vd, "isLive"));
        String thumb = bestThumb(Json.path(vd, "thumbnail", "thumbnails"));
        if (!thumb.isEmpty()) info.thumb = upgradeThumb(thumb);
        Object micro = Json.path(resp, "microformat", "playerMicroformatRenderer");
        if (info.description.isEmpty()) {
            String d = Json.runsText(Json.get(micro, "description"));
            if (!d.isEmpty()) info.description = d;
        }
        if (info.author.isEmpty()) {
            String owner = Json.str(micro, "ownerChannelName");
            if (owner != null) info.author = owner;
        }
        parseChapters(info, resp);
    }

    static void parseSongInfoNext(SongInfo info, Object resp) {
        if (resp == null) return;
        List<Object> browseIds = new ArrayList<>();
        Json.findAll(resp, "browseId", browseIds);
        for (Object b : browseIds) {
            String id = Json.str(b);
            if (id == null) continue;
            if (id.startsWith("MPLYt") && info.lyricsBrowseId.isEmpty())
                info.lyricsBrowseId = id;
            else if (id.startsWith("MPREb") && info.albumBrowseId.isEmpty())
                info.albumBrowseId = id;
            else if (id.startsWith("UC") && info.artistBrowseId.isEmpty())
                info.artistBrowseId = id;
        }
        // Álbum/artista desde la fila de la canción en la radio/next.
        List<Object> rows = new ArrayList<>();
        Json.findAll(resp, "playlistPanelVideoRenderer", rows);
        for (Object row : rows) {
            if (!info.videoId.equals(Json.str(row, "videoId"))) continue;
            if (info.title.isEmpty())
                info.title = Json.runsText(Json.get(row, "title"));
            String byline = Json.runsText(Json.get(row, "longBylineText"));
            if (!byline.isEmpty()) {
                String[] parts = byline.split("•");
                if (parts.length > 0 && info.author.isEmpty())
                    info.author = parts[0].trim();
                if (parts.length > 1 && info.album.isEmpty()) {
                    String maybeAlbum = parts[1].trim();
                    if (!maybeAlbum.isEmpty()
                            && parseDurationSeconds(maybeAlbum) == 0)
                        info.album = maybeAlbum;
                }
            }
            break;
        }
        parseChapters(info, resp);
    }

    private static void parseChapters(SongInfo info, Object resp) {
        if (!info.chapterTitles.isEmpty()) return;
        List<Object> markers = new ArrayList<>();
        Json.findAll(resp, "macroMarkersListItemRenderer", markers);
        for (Object m : markers) {
            String title = Json.runsText(Json.get(m, "title"));
            if (title.isEmpty()) continue;
            long startMs = 0;
            Object secs = Json.path(m, "onTap", "watchEndpoint", "startTimeSeconds");
            if (secs instanceof Number) startMs = ((Number) secs).longValue() * 1000L;
            info.chapterTitles.add(title);
            info.chapterStartMs.add(startMs);
        }
    }

    // ---------- clientes de audio adaptativos ----------
    private static final class Client {
        // label: identidad interna/estadísticas (puede diferir del
        // clientName, p. ej. una variante TVHTML5 Samsung futura).
        final String label, name, version, ua, clientId, key, extra;
        int ok, fail;
        long cooldownUntil;
        long lastLatencyMs = -1;
        long lastSuccessAt;
        long lastFailureAt;
        String lastDetail = "";
        Client(String n, String v, String ua, String id, String key, String extra) {
            this(n, n, v, ua, id, key, extra);
        }
        Client(String label, String n, String v, String ua, String id,
               String key, String extra) {
            this.label = label; name = n; version = v; this.ua = ua;
            clientId = id; this.key = key; this.extra = extra;
        }
        synchronized int score() { return ok * 3 - fail; }
    }

    private List<Client> defaultClients() {
        List<Client> l = new ArrayList<>();
        l.add(new Client("VISIONOS", "1.02",
                "com.apple.visionos.youtube/1.02 (RealityDevice14,1; U; CPU visionOS 2_0 like Mac OS X)", "101",
                "",
                "\"deviceMake\":\"Apple\",\"deviceModel\":\"RealityDevice14,1\",\"osName\":\"visionOS\",\"osVersion\":\"2.0\""));
        l.add(new Client("ANDROID", "20.10.38",
                "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip", "3",
                "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
                "\"androidSdkVersion\":30,\"osName\":\"Android\",\"osVersion\":\"11\""));
        l.add(new Client("IOS", "20.10.4",
                "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)", "5",
                "AIzaSyB-63vPrdThhKuerbB2N_l7K_zuPL84-7E",
                "\"deviceMake\":\"Apple\",\"deviceModel\":\"iPhone16,2\",\"osName\":\"iPhone\",\"osVersion\":\"18.3.2.22D82\""));
        // IOS_PRODUCER: probada en vivo 2026-12-27 desde este entorno
        // (audio AAC 131 kbps directo, rango >1 MB HTTP 206). Tier bajo:
        // nunca por delante de VISIONOS/ANDROID/IOS. Las sondas de
        // TVHTML5 Samsung / WEB_EMBEDDED / ANDROID_EMBEDDED ese día no
        // entregaron audio y NO se agregaron.
        l.add(new Client("IOS_PRODUCER", "0.147.945",
                "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)", "92",
                "",
                "\"deviceMake\":\"Apple\",\"deviceModel\":\"iPhone16,2\",\"osName\":\"iPhone\",\"osVersion\":\"18.3.2.22D82\""));
        l.add(new Client("ANDROID_VR", "1.60.19",
                "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L) gzip", "28",
                "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
                "\"deviceMake\":\"Oculus\",\"deviceModel\":\"Quest 3\",\"osName\":\"Android\",\"osVersion\":\"12L\",\"androidSdkVersion\":32"));
        l.add(new Client("ANDROID_MUSIC", "7.27.52",
                "com.google.android.apps.youtube.music/7.27.52 (Linux; U; Android 11) gzip", "21",
                "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
                "\"androidSdkVersion\":30,\"osName\":\"Android\",\"osVersion\":\"11\""));
        l.add(new Client("TVHTML5_SIMPLY_EMBEDDED_PLAYER", "2.0",
                UA_WEB, "85", "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
                "\"deviceMake\":\"Samsung\",\"deviceModel\":\"SmartTV\",\"osName\":\"Tizen\",\"osVersion\":\"6.0\""));
        l.add(new Client("MWEB", "2.20241202.01.00",
                "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 "
                + "(KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1", "2",
                "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
                "\"deviceMake\":\"Apple\",\"deviceModel\":\"iPhone\",\"osName\":\"iPhone\",\"osVersion\":\"17.0\""));
        // Rutas extra 0.5, siempre en tiers bajos (ver clientTier): solo se
        // prueban si las buenas no entregaron audio, con el mismo
        // aprendizaje/enfriamiento. Sin cuenta ni Premium. Donde no se
        // conoce la clave pública del cliente se va sin clave (el endpoint
        // player suele aceptar contexto+headers), no se inventa ninguna.
        // No están verificadas en vivo desde aquí: su estado real se ve en
        // healthCheck/auto-prueba en el teléfono.
        l.add(new Client("IOS_MUSIC", "7.27.52",
                "com.google.ios.youtubemusic/7.27.52 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)", "26",
                "",
                "\"deviceMake\":\"Apple\",\"deviceModel\":\"iPhone16,2\",\"osName\":\"iPhone\",\"osVersion\":\"18.3.2.22D82\""));
        l.add(new Client("ANDROID_TESTSUITE", "1.9",
                "com.google.android.youtube/1.9 (Linux; U; Android 11) gzip", "30",
                "",
                "\"androidSdkVersion\":30,\"osName\":\"Android\",\"osVersion\":\"11\""));
        l.add(new Client("ANDROID_CREATOR", "24.47.100",
                "com.google.android.apps.youtube.creator/24.47.100 (Linux; U; Android 11) gzip", "14",
                "",
                "\"androidSdkVersion\":30,\"osName\":\"Android\",\"osVersion\":\"11\""));
        l.add(new Client("TVHTML5", "7.20241202.19.00",
                "Mozilla/5.0 (SMART-TV; Linux; Tizen 6.0) AppleWebkit/538.1 (KHTML, like Gecko) "
                + "SamsungBrowser/1.1 TV Safari/538.1", "7",
                "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
                "\"deviceMake\":\"Samsung\",\"deviceModel\":\"SmartTV\",\"osName\":\"Tizen\",\"osVersion\":\"6.0\""));
        // WEB_REMIX/WEB casi siempre entregan signatureCipher: quedan al
        // final y su diagnóstico dice «requiere descifrado» sin fingir
        // reproducción; si un día entregan URL directa, se aprovecha.
        l.add(new Client("WEB_REMIX", "1.20241202.01.00",
                UA_WEB, "67", "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
                "\"osName\":\"Windows\",\"osVersion\":\"10.0\""));
        l.add(new Client("WEB", "2.20241202.01.00",
                UA_WEB, "1", "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
                "\"osName\":\"Windows\",\"osVersion\":\"10.0\""));
        return l;
    }

    private synchronized List<Client> audioClients() {
        if (configuredClients == null) configuredClients = defaultClients();
        return configuredClients;
    }

    /**
     * Nivel de ruta: las probadas buenas en el teléfono van primero y
     * ninguna ruta extra (ni una importada por config) puede ponerse por
     * delante de VISIONOS/ANDROID/IOS. Las conocidas malas en el HONOR
     * (VR/MUSIC/TV embebida/MWEB) van en el 3, las extra nuevas en el 4,
     * TVHTML5 en el 5 y las que suelen venir cifradas (WEB_REMIX/WEB) al
     * final. Un nombre desconocido importado cae en el 4.
     */
    private static int clientTier(String name) {
        // 2026-12-29: ANDROID/IOS relegados (cortan a 1 MB); las que
        // completan son VISIONOS e IOS_PRODUCER (+ HLS). ANDROID/IOS
        // quedan de respaldo limitado, fuera del OMEGA ROUTER.
        if ("VISIONOS".equals(name)) return 0;
        if ("IOS_PRODUCER".equals(name)) return 1;
        if ("ANDROID".equals(name)) return 2;
        if ("IOS".equals(name)) return 3;
        if ("ANDROID_VR".equals(name) || "ANDROID_MUSIC".equals(name)
                || "TVHTML5_SIMPLY_EMBEDDED_PLAYER".equals(name)
                || "MWEB".equals(name)) return 4;
        if ("TVHTML5".equals(name)) return 6;
        if ("WEB_REMIX".equals(name) || "WEB".equals(name)) return 7;
        return 5;
    }

    /** Rutas buenas conocidas: una config no puede quitarlas todas. */
    private static final String[] GOOD_CLIENTS = {"VISIONOS", "ANDROID", "IOS"};

    /** Nombres InnerTube conocidos (para validar configs importadas). */
    private static final Set<String> KNOWN_CLIENTS = new HashSet<>();
    static {
        Collections.addAll(KNOWN_CLIENTS, "VISIONOS", "ANDROID", "IOS",
                "ANDROID_VR", "ANDROID_MUSIC", "IOS_MUSIC", "ANDROID_CREATOR",
                "IOS_CREATOR", "ANDROID_TESTSUITE", "TVHTML5",
                "TVHTML5_SIMPLY_EMBEDDED_PLAYER", "MWEB", "WEB", "WEB_REMIX",
                "WEB_CREATOR", "ANDROID_EMBEDDED_PLAYER", "IOS_PRODUCER",
                "WEB_EMBEDDED_PLAYER", "ANDROID_KIDS", "IOS_KIDS",
                "TVHTML5_FOR_KIDS", "ANDROID_UNPLUGGED", "IOS_UNPLUGGED");
    }

    /**
     * Orden adaptativo: primero las rutas buenas conocidas (VISIONOS,
     * ANDROID, IOS, en ese orden: VISIONOS no tiene el límite de ~1 MB),
     * luego el resto por puntaje aprendido; enfriadas siempre al final.
     */
    private List<Client> orderedClients() {
        List<Client> l = new ArrayList<>(audioClients());
        long now = System.currentTimeMillis();
        Collections.sort(l, new Comparator<Client>() {
            public int compare(Client a, Client b) {
                boolean ac, bc;
                synchronized (a) { ac = a.cooldownUntil > now; }
                synchronized (b) { bc = b.cooldownUntil > now; }
                if (ac != bc) return ac ? 1 : -1;
                int tier = Integer.compare(clientTier(a.label), clientTier(b.label));
                if (tier != 0) return tier;
                return Integer.compare(b.score(), a.score());
            }
        });
        return l;
    }

    /**
     * Rutas sabidas malas ahora mismo: enfriadas por anti-bot o con fallos
     * repetidos sin un solo éxito (TV/MWEB/VR/MUSIC en el HONOR de Arias).
     * No se prueban si una ruta buena ya resolvió; solo como último recurso
     * cuando ninguna buena entregó audio. Un éxito (auto-prueba incluida)
     * limpia el enfriamiento vía recordClient.
     */
    public synchronized Set<String> knownBadClients() {
        Set<String> bad = new HashSet<>();
        long now = System.currentTimeMillis();
        for (Client c : audioClients())
            synchronized (c) {
                if (c.cooldownUntil > now || (c.ok == 0 && c.fail >= 2))
                    bad.add(c.label);
            }
        return bad;
    }

    private void recordClient(Client c, boolean success, boolean botBlocked) {
        recordClient(c, success, botBlocked, -1, "");
    }

    private void recordClient(Client c, boolean success, boolean botBlocked,
                              long latencyMs, String detail) {
        synchronized (c) {
            if (latencyMs >= 0) c.lastLatencyMs = latencyMs;
            if (detail != null && !detail.isEmpty()) c.lastDetail = detail;
            if (success) {
                c.ok++;
                c.cooldownUntil = 0;
                c.fail = Math.max(0, c.fail - 2);
                c.lastSuccessAt = System.currentTimeMillis();
            } else {
                c.fail++;
                c.lastFailureAt = System.currentTimeMillis();
                if (botBlocked)
                    c.cooldownUntil = System.currentTimeMillis() + 30 * 60_000L;
            }
        }
        persistState();
    }

    /** Diagnóstico exportable en JSON: métricas por ruta, sin URLs. */
    public String exportDiagnosticsJson() {
        StringBuilder b = new StringBuilder();
        b.append("{\"configVersion\":").append(configVersion)
         .append(",\"webRemixVersion\":\"").append(Json.esc(webRemixVersion)).append("\"")
         .append(",\"lastWebRefreshAt\":").append(lastWebRefreshAt)
         .append(",\"lastWebRefreshResult\":\"")
         .append(Json.esc(lastWebRefreshResult)).append("\"")
         .append(",\"circuitOpen\":").append(circuitOpen())
         .append(",\"routes\":[");
        boolean first = true;
        for (Client c : audioClients()) {
            if (!first) b.append(',');
            first = false;
            synchronized (c) {
                b.append("{\"route\":\"").append(Json.esc(c.label)).append("\"")
                 .append(",\"ok\":").append(c.ok)
                 .append(",\"fail\":").append(c.fail)
                 .append(",\"cooldownUntil\":").append(c.cooldownUntil)
                 .append(",\"lastLatencyMs\":").append(c.lastLatencyMs)
                 .append(",\"lastSuccessAt\":").append(c.lastSuccessAt)
                 .append(",\"lastFailureAt\":").append(c.lastFailureAt)
                 .append(",\"lastDetail\":\"").append(Json.esc(c.lastDetail)).append("\"}");
            }
        }
        return b.append("]}").toString();
    }

    /** Diagnóstico exportable en texto llano. */
    public String diagnosticsText() {
        StringBuilder b = new StringBuilder();
        b.append("extractorOMEGA · config v").append(configVersion)
         .append(" · WEB_REMIX ").append(webRemixVersion)
         .append(" · cortacircuitos ").append(circuitOpen() ? "abierto" : "cerrado")
         .append('\n');
        b.append("Refresco versión web: ");
        if (lastWebRefreshAt <= 0) {
            b.append("sin intento todavía");
        } else {
            b.append(lastWebRefreshResult.isEmpty()
                            ? "sin resultado" : lastWebRefreshResult)
             .append(" · último intento ")
             .append(new java.text.SimpleDateFormat("dd/MM/yyyy HH:mm",
                            java.util.Locale.US)
                     .format(new java.util.Date(lastWebRefreshAt)));
        }
        b.append('\n').append(router.diagnosticsText()).append('\n');
        for (Client c : audioClients()) {
            synchronized (c) {
                b.append(c.label).append(": ok=").append(c.ok)
                 .append(" fail=").append(c.fail)
                 .append(" latencia=").append(c.lastLatencyMs < 0
                         ? "-" : c.lastLatencyMs + " ms")
                 .append(c.cooldownUntil > System.currentTimeMillis()
                         ? " enfriado" : "")
                 .append(c.lastDetail.isEmpty() ? "" : " · " + c.lastDetail)
                 .append('\n');
            }
        }
        return b.toString().trim();
    }

    private void persistState() {
        if (stateStore == null) return;
        try { stateStore.save(exportState()); } catch (Exception ignored) { }
    }

    /** Estado persistible: aprendizaje de clientes + versión de config. */
    public String exportState() {
        StringBuilder b = new StringBuilder();
        b.append("{\"configVersion\":").append(configVersion)
         .append(",\"webRemixVersion\":\"").append(Json.esc(webRemixVersion)).append("\"")
         .append(",\"lastWebRefreshAt\":").append(lastWebRefreshAt)
         .append(",\"lastWebRefreshResult\":\"")
         .append(Json.esc(lastWebRefreshResult)).append("\"");
        if (visitorData != null && !visitorData.isEmpty())
            b.append(",\"visitorData\":\"").append(Json.esc(visitorData)).append("\"");
        if (appliedConfig != null)
            b.append(",\"clientConfig\":\"").append(Json.esc(appliedConfig)).append("\"");
        b.append(",\"router\":\"").append(Json.esc(router.exportState())).append("\"");
        b.append(",\"clients\":[");
        boolean first = true;
        for (Client c : audioClients()) {
            if (!first) b.append(',');
            first = false;
            synchronized (c) {
                b.append("{\"name\":\"").append(Json.esc(c.label)).append("\"")
                 .append(",\"ok\":").append(c.ok)
                 .append(",\"fail\":").append(c.fail)
                 .append(",\"cooldownUntil\":").append(c.cooldownUntil)
                 .append(",\"lastLatencyMs\":").append(c.lastLatencyMs)
                 .append(",\"lastSuccessAt\":").append(c.lastSuccessAt)
                 .append(",\"lastFailureAt\":").append(c.lastFailureAt)
                 .append('}');
            }
        }
        return b.append("]}").toString();
    }

    private void restoreState(String json) {
        Object root = Json.parse(json);
        // Primero la config (define los clientes); las estadísticas van después.
        String cfg = Json.str(root, "clientConfig");
        if (cfg != null) {
            StateStore store = stateStore;
            stateStore = null; // no sobrescribir el estado a medio restaurar
            try { applyClientConfig(cfg); }
            finally { stateStore = store; }
        }
        // Estados viejos sin clientConfig vuelven a versión 1 para poder reimportar.
        String wr = Json.str(root, "webRemixVersion");
        if (wr != null && wr.matches("[0-9.]+")) webRemixVersion = wr;
        String vd = Json.str(root, "visitorData");
        if (vd != null && vd.length() >= 10 && vd.length() <= 300
                && !hasControlChars(vd)) visitorData = vd;
        // Estado viejo (Beta 0.1 / Alfa 0.5) no trae estos campos:
        // quedan en 0/"" y el primer refresco no se frena.
        Object lwr = Json.get(root, "lastWebRefreshAt");
        if (lwr instanceof Number) {
            long at = ((Number) lwr).longValue();
            if (at > 0 && at <= System.currentTimeMillis() + 5 * 60_000L)
                lastWebRefreshAt = at;
        }
        String lwrr = Json.str(root, "lastWebRefreshResult");
        if ("cambio".equals(lwrr) || "sin-cambio".equals(lwrr)
                || "fallo".equals(lwrr)) lastWebRefreshResult = lwrr;
        String routerState = Json.str(root, "router");
        if (routerState != null) router.restoreState(routerState);
        List<Object> arr = Json.arr(Json.get(root, "clients"));
        if (arr == null) return;
        for (Object o : arr) {
            String name = Json.str(o, "name");
            for (Client c : audioClients()) {
                if (c.label.equals(name) || c.name.equals(name)) {
                    synchronized (c) {
                        Object ok = Json.get(o, "ok"), fail = Json.get(o, "fail"),
                               cd = Json.get(o, "cooldownUntil"),
                               lat = Json.get(o, "lastLatencyMs"),
                               ls = Json.get(o, "lastSuccessAt"),
                               lf = Json.get(o, "lastFailureAt");
                        if (ok instanceof Number) c.ok = ((Number) ok).intValue();
                        if (fail instanceof Number) c.fail = ((Number) fail).intValue();
                        if (cd instanceof Number) c.cooldownUntil = ((Number) cd).longValue();
                        if (lat instanceof Number) c.lastLatencyMs = ((Number) lat).longValue();
                        if (ls instanceof Number) c.lastSuccessAt = ((Number) ls).longValue();
                        if (lf instanceof Number) c.lastFailureAt = ((Number) lf).longValue();
                    }
                }
            }
        }
    }

    /**
     * Configuración de clientes importable sin recompilar.
     * Formato: {"version":2,"webRemixVersion":"1.2025...","clients":[
     *   {"name":"ANDROID","version":"20.11.1","ua":"...","clientId":"3",
     *    "key":"...","extra":{"androidSdkVersion":30}}]}
     *
     * Validación estricta antes de aplicar (una config mala no rompe
     * nada y el mensaje dice por qué, en español): versión entera más
     * nueva y razonable, 1–16 clientes sin duplicados, nombres conocidos
     * InnerTube o con formato estricto (los desconocidos se aceptan pero
     * caen en tier bajo y se avisan), versión/UA/clientId/clave con
     * formato y límites (sin caracteres que rompan el JSON o las
     * cabeceras), extra plano sin claves que pisen el contexto, y al
     * menos una ruta buena conocida (VISIONOS/ANDROID/IOS): una config
     * que quite todas las rutas buenas se rechaza.
     * Para remoto firmado faltaría: servidor propio, firma de la config y
     * verificación de esa firma en la app antes de aplicar.
     */
    public String applyClientConfig(String json) {
        if (json == null || json.trim().isEmpty())
            return "Config rechazada: está vacía.";
        if (json.length() > 64_000)
            return "Config rechazada: es demasiado grande (máximo 64 KB).";
        Object root;
        try { root = Json.parse(json); }
        catch (Exception e) { return "Config rechazada: no es JSON válido."; }
        Map<String, Object> rootMap = Json.obj(root);
        if (rootMap == null)
            return "Config rechazada: la raíz debe ser un objeto JSON.";
        for (String k : rootMap.keySet())
            if (!k.equals("version") && !k.equals("webRemixVersion")
                    && !k.equals("clients"))
                return "Config rechazada: campo no reconocido «" + k + "».";
        Object v = Json.get(root, "version");
        if (!(v instanceof Number))
            return "Config rechazada: falta la versión (número entero).";
        double vd = ((Number) v).doubleValue();
        if (vd != Math.rint(vd) || vd < 1 || vd > 1_000_000)
            return "Config rechazada: la versión debe ser un entero razonable.";
        int version = (int) vd;
        if (version <= configVersion)
            return "Config rechazada: versión " + version + " no es más nueva que la actual ("
                    + configVersion + ").";
        String wr = Json.str(root, "webRemixVersion");
        if (Json.get(root, "webRemixVersion") != null
                && (wr == null || !wr.matches("[0-9]+(\\.[0-9]+){2,4}")))
            return "Config rechazada: webRemixVersion con formato inválido.";
        List<Object> arr = Json.arr(Json.get(root, "clients"));
        if (arr == null || arr.isEmpty() || arr.size() > 16)
            return "Config rechazada: la lista de clientes debe tener entre 1 y 16 rutas.";

        List<Client> fresh = new ArrayList<>();
        Set<String> names = new HashSet<>();
        List<String> unknown = new ArrayList<>();
        int goodRoutes = 0;
        for (Object o : arr) {
            Map<String, Object> cm = Json.obj(o);
            if (cm == null)
                return "Config rechazada: cada cliente debe ser un objeto JSON.";
            for (String k : cm.keySet())
                if (!k.equals("name") && !k.equals("version") && !k.equals("ua")
                        && !k.equals("clientId") && !k.equals("key")
                        && !k.equals("extra"))
                    return "Config rechazada: campo no reconocido «" + k
                            + "» en un cliente.";
            String name = Json.str(o, "name"), ver = Json.str(o, "version"),
                   ua = Json.str(o, "ua"), cid = Json.str(o, "clientId"),
                   key = Json.str(o, "key");
            if (name == null || !name.matches("[A-Z][A-Z0-9_]{1,39}"))
                return "Config rechazada: nombre de cliente inválido"
                        + (name == null ? "." : " «" + name + "».")
                        + " Debe ser como ANDROID o IOS_MUSIC.";
            if (!names.add(name))
                return "Config rechazada: cliente duplicado «" + name + "».";
            if (!KNOWN_CLIENTS.contains(name)) unknown.add(name);
            for (String good : GOOD_CLIENTS) if (good.equals(name)) goodRoutes++;
            if (ver == null || !ver.matches("[0-9]+(\\.[0-9]+){0,4}"))
                return "Config rechazada: versión inválida en " + name
                        + " (ejemplo válido: 20.11.1).";
            if (ua == null || ua.length() < 10 || ua.length() > 300
                    || hasControlChars(ua)
                    || (!ua.contains("/") && !ua.startsWith("Mozilla")))
                return "Config rechazada: User-Agent inválido en " + name + ".";
            if (cid == null || !cid.matches("[0-9]{1,4}")
                    || Integer.parseInt(cid) == 0)
                return "Config rechazada: clientId inválido en " + name + ".";
            if (key != null && !key.matches("[A-Za-z0-9_-]{0,80}"))
                return "Config rechazada: clave con formato inválido en " + name + ".";
            String extraJson = "";
            Object extra = Json.get(o, "extra");
            if (extra != null) {
                Map<String, Object> em = Json.obj(extra);
                if (em == null)
                    return "Config rechazada: extra debe ser un objeto plano en "
                            + name + ".";
                for (Map.Entry<String, Object> e : em.entrySet()) {
                    String ek = e.getKey();
                    if (!ek.matches("[a-zA-Z][a-zA-Z0-9_]{0,30}")
                            || ek.equals("clientName") || ek.equals("clientVersion")
                            || ek.equals("visitorData") || ek.equals("hl")
                            || ek.equals("gl") || ek.equals("utcOffsetMinutes"))
                        return "Config rechazada: clave extra no permitida «" + ek
                                + "» en " + name + ".";
                    Object ev = e.getValue();
                    if (ev instanceof String) {
                        String sv = (String) ev;
                        if (sv.length() > 80 || hasControlChars(sv)
                                || sv.contains("\"") || sv.contains("\\"))
                            return "Config rechazada: valor extra inválido en "
                                    + name + " («" + ek + "»).";
                    } else if (!(ev instanceof Number) && !(ev instanceof Boolean)) {
                        return "Config rechazada: extra solo admite texto, "
                                + "números o booleanos en " + name + ".";
                    }
                }
                extraJson = stripBraces(Json.stringify(extra));
                if (extraJson.length() > 600)
                    return "Config rechazada: extra demasiado largo en " + name + ".";
            }
            fresh.add(new Client(name, ver, ua, cid, key == null ? "" : key, extraJson));
        }
        if (goodRoutes == 0)
            return "Config rechazada: quitaría todas las rutas buenas conocidas"
                    + " (VISIONOS, ANDROID, IOS). Deja al menos una.";

        synchronized (this) {
            // Conserva lo aprendido de clientes con el mismo nombre.
            for (Client n : fresh) for (Client old : audioClients())
                if (old.label.equals(n.label)) {
                    synchronized (old) {
                        n.ok = old.ok; n.fail = old.fail;
                        n.cooldownUntil = old.cooldownUntil;
                        n.lastLatencyMs = old.lastLatencyMs;
                        n.lastSuccessAt = old.lastSuccessAt;
                        n.lastFailureAt = old.lastFailureAt;
                        n.lastDetail = old.lastDetail;
                    }
                }
            configuredClients = fresh;
            configVersion = version;
            appliedConfig = json;
            if (wr != null) webRemixVersion = wr;
            synchronized (audioCache) { audioCache.clear(); audioCacheAt.clear(); }
            synchronized (searchCache) { searchCache.clear(); searchCacheAt.clear(); }
        }
        persistState();
        StringBuilder msg = new StringBuilder("Config aplicada: versión ")
                .append(version).append(" con ").append(fresh.size())
                .append(" clientes.");
        if (goodRoutes == 1)
            msg.append(" Ojo: solo queda una ruta buena conocida.");
        if (!unknown.isEmpty())
            msg.append(" Clientes no conocidos (tier bajo): ")
               .append(String.join(", ", unknown)).append('.');
        return msg.toString();
    }

    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < 0x20) return true;
        return false;
    }

    private static String stripBraces(String s) {
        s = s.trim();
        if (s.startsWith("{") && s.endsWith("}")) return s.substring(1, s.length() - 1);
        return "";
    }

    public int configVersion() { return configVersion; }

    /**
     * Config remota firmada: solo se aplica si la firma ECDSA P-256
     * (SHA256withECDSA) verifica contra la clave pública dada
     * (X.509 en Base64). La firma va sobre los bytes UTF-8 exactos
     * del JSON de config. Sin servidor real todavía: la pieza queda
     * lista y probada offline.
     */
    public String applySignedClientConfig(String configJson,
                                          String signatureBase64,
                                          String publicKeyBase64) {
        if (configJson == null || signatureBase64 == null || publicKeyBase64 == null)
            return "Config firmada rechazada: faltan datos.";
        try {
            byte[] keyBytes = Base64.getDecoder().decode(publicKeyBase64.trim());
            PublicKey key = KeyFactory.getInstance("EC")
                    .generatePublic(new X509EncodedKeySpec(keyBytes));
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initVerify(key);
            sig.update(configJson.getBytes(StandardCharsets.UTF_8));
            boolean ok = sig.verify(Base64.getDecoder().decode(signatureBase64.trim()));
            if (!ok) return "Config firmada rechazada: la firma no verifica.";
        } catch (Exception e) {
            return "Config firmada rechazada: firma o clave inválida ("
                    + e.getClass().getSimpleName() + ").";
        }
        return applyClientConfig(configJson);
    }

    /**
     * Baja un sobre firmado por HTTPS (límite 128 KB) y lo aplica:
     * {"configJson":"...","signature":"base64"}. Solo HTTPS.
     */
    public String fetchAndApplySignedConfig(String url, String publicKeyBase64) {
        if (url == null || !url.startsWith("https://"))
            return "Config firmada rechazada: la URL debe ser HTTPS.";
        try {
            String envelope = httpGet(url, null, 128_000);
            Object root = Json.parse(envelope);
            String configJson = Json.str(root, "configJson");
            String signature = Json.str(root, "signature");
            if (configJson == null || signature == null)
                return "Config firmada rechazada: sobre sin configJson/signature.";
            return applySignedClientConfig(configJson, signature, publicKeyBase64);
        } catch (Exception e) {
            return "Config firmada rechazada: no se pudo bajar ("
                    + e.getMessage() + ").";
        }
    }

    // ---------- resolución de audio ----------
    /** Resultado por intento: sin estado compartido entre hilos. */
    private static final class AttemptResult {
        Audio audio;
        boolean botBlocked;
        boolean sabr;
        boolean poTokenRequired;
        int cipheredFormats;
        String detail = "";
        long latencyMs;
    }

    public Audio resolveAudio(String videoId, Diag diag) throws Exception {
        return resolveAudio(videoId, Quality.AAC, diag, false);
    }

    public Audio resolveAudio(String videoId, Quality quality, Diag diag,
                              boolean forceRefresh) throws Exception {
        return resolveAudio(videoId, quality, diag, forceRefresh, null);
    }

    /**
     * Resuelve audio probando rutas en orden adaptativo, con carrera
     * con ventaja entre las dos primeras rutas buenas, cortacircuitos
     * anti-bot, preferencia por enlaces verificados más allá de 1 MB
     * y deduplicación de resoluciones simultáneas de la misma canción.
     * Los clientes en {@code excludedClients} se saltan.
     */
    public Audio resolveAudio(final String videoId, final Quality quality,
                              final Diag diag, final boolean forceRefresh,
                              final Set<String> excludedClients)
            throws Exception {
        boolean dedup = excludedClients == null || excludedClients.isEmpty();
        if (!dedup) return resolveInternal(videoId, quality, diag, forceRefresh, excludedClients);
        String key = videoId + "|" + quality + "|" + forceRefresh;
        java.util.concurrent.FutureTask<Audio> task =
                new java.util.concurrent.FutureTask<Audio>(
                        new java.util.concurrent.Callable<Audio>() {
                            public Audio call() throws Exception {
                                return resolveInternal(videoId, quality, diag,
                                        forceRefresh, null);
                            }
                        });
        Future<Audio> existing = inFlight.putIfAbsent(key, task);
        if (existing != null) {
            try { return existing.get(); }
            catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof Exception) throw (Exception) cause;
                throw e;
            }
        }
        try {
            task.run();
            return task.get();
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        } finally {
            inFlight.remove(key, task);
        }
    }

    private Audio resolveInternal(String videoId, Quality quality, Diag diag,
                                  boolean forceRefresh,
                                  Set<String> excludedClients)
            throws Exception {
        String cacheKey = videoId + "|" + quality;
        if (!forceRefresh) {
            Audio cached = audioCacheGet(cacheKey);
            if (cached != null && (excludedClients == null
                    || !excludedClients.contains(cached.client))) {
                if (diag != null) diag.log("Audio desde caché (" + cached.client + ")");
                return cached;
            }
        }
        List<String> attempts = new ArrayList<>();
        if (circuitOpen()) {
            long mins = Math.max(1,
                    (circuitOpenUntil - System.currentTimeMillis() + 59_999) / 60_000);
            attempts.add("cortacircuitos anti-bot abierto (~" + mins + " min, "
                    + circuitReason + ")");
            throw new AudioResolveException(
                    "Pausa anti-bot (" + ("429".equals(circuitReason)
                            ? "YouTube respondió HTTP 429"
                            : "las rutas buenas pidieron confirmar que no eres un bot")
                            + "): el extractor espera ~" + mins
                            + " min antes de volver a pedir audio. "
                            + "No se rota identidad ni se reintenta en bucle.",
                    false, attempts);
        }
        List<Client> ordered = orderedClients();
        long now = System.currentTimeMillis();
        boolean allCooled = !ordered.isEmpty();
        for (Client c : ordered) {
            synchronized (c) { if (c.cooldownUntil <= now) allCooled = false; }
        }
        if (allCooled) {
            for (Client c : audioClients())
                synchronized (c) { c.cooldownUntil = 0; }
            persistState();
            ordered = orderedClients();
        }
        List<Client> queue = new ArrayList<>();
        for (Client c : ordered)
            if (excludedClients == null || !excludedClients.contains(c.label))
                queue.add(c);

        ResolveState st = new ResolveState();
        st.attempts = attempts;

        // Carrera con ventaja: la primera ruta buena sale sola; solo
        // si tarda >700 ms se lanza la segunda en paralelo. En el caso
        // normal rápido no hay golpe extra.
        int startIndex = 0;
        if (queue.size() >= 2
                && clientTier(queue.get(0).label) <= 2
                && clientTier(queue.get(1).label) <= 2) {
            Audio raced = raceFirstTwo(queue.get(0), queue.get(1),
                    videoId, quality, diag, st);
            startIndex = 2;
            if (raced != null) {
                if (checkBeyond1Mb(raced, diag)) {
                    finishSuccess(cacheKey, raced, st);
                    return raced;
                }
                st.fallback = raced;
                attempts.add(raced.client + ": enlace limitado tras 1 MB, "
                        + "queda como último recurso");
                if (!st.raceSecondKnown) startIndex = 1;
            } else if (!st.raceSecondKnown && !st.stop) {
                // La primera falló rápido: la segunda aún no se probó.
                startIndex = 1;
            }
            if (st.stop) return finishOrThrow(cacheKey, st);
        }

        for (int i = startIndex; i < queue.size(); i++) {
            Client c = queue.get(i);
            Audio a = tryRoute(c, videoId, quality, diag, st);
            if (a != null) {
                if (checkBeyond1Mb(a, diag)) {
                    finishSuccess(cacheKey, a, st);
                    return a;
                }
                if (st.fallback == null) st.fallback = a;
                attempts.add(a.client + ": enlace limitado tras 1 MB, "
                        + "queda como último recurso");
            }
            if (st.stop) break;
        }
        return finishOrThrow(cacheKey, st);
    }

    private static final class ResolveState {
        List<String> attempts;
        Audio fallback;
        Client fallbackClient;
        int tried;
        int networkFails;
        int botCount;
        boolean stop;
        boolean raceSecondKnown;
    }

    private Audio finishOrThrow(String cacheKey, ResolveState st) throws Exception {
        if (st.fallback != null) {
            if (st.fallbackClient != null)
                recordClient(st.fallbackClient, true, false, -1,
                        "audio limitado tras 1 MB (último recurso)");
            audioCachePut(cacheKey, st.fallback);
            return st.fallback;
        }
        boolean network = st.networkFails >= 2
                || (st.networkFails == 1 && st.tried == 1);
        String summary = String.join(" · ", st.attempts);
        throw new AudioResolveException(network
                ? "Sin conexión o red inestable al pedir el audio. " + summary
                : "Ninguna ruta entregó audio. " + summary, network, st.attempts);
    }

    private void finishSuccess(String cacheKey, Audio a, ResolveState st) {
        audioCachePut(cacheKey, a);
    }

    /** Una ruta secuencial; actualiza estado y devuelve audio o null. */
    private Audio tryRoute(Client c, String videoId, Quality quality,
                           Diag diag, ResolveState st) {
        st.tried++;
        if (diag != null) diag.log("Probando ruta " + c.label + "…");
        long t0 = System.currentTimeMillis();
        try {
            AttemptResult r = tryClient(c, videoId, quality, diag);
            r.latencyMs = System.currentTimeMillis() - t0;
            if (r.audio != null) {
                st.fallbackClient = c;
                recordClient(c, true, false, r.latencyMs, "OK");
                return r.audio;
            }
            recordClient(c, false, r.botBlocked, r.latencyMs, r.detail);
            st.attempts.add(c.label + ": " + (r.detail.isEmpty()
                    ? "no entregó audio directo" : r.detail));
            if (r.botBlocked) noteBotBlocked(c, st);
            return null;
        } catch (Exception e) {
            return handleRouteError(c, e, diag, st,
                    System.currentTimeMillis() - t0);
        }
    }

    private Audio handleRouteError(Client c, Exception e, Diag diag,
                                   ResolveState st, long latencyMs) {
        boolean network = isNetworkError(e);
        int code = httpCodeOf(e);
        if (network) st.networkFails++;
        if (!network)
            recordClient(c, false, code == 429, latencyMs, String.valueOf(e.getMessage()));
        String msg = c.label + ": " + e.getMessage();
        if (diag != null) diag.log("✗ " + msg);
        st.attempts.add(msg);
        if (network && st.networkFails >= 2) st.stop = true;
        if (code == 429) {
            openCircuit(Math.max(retryAfterOf(e), 60_000L), "429");
            st.attempts.add("cortacircuitos: HTTP 429, se deja de probar rutas");
            st.stop = true;
        }
        return null;
    }

    /**
     * Carrera con ventaja entre dos rutas buenas. El perdedor se
     * cancela y NO castiga estadísticas ni enfría su ruta.
     */
    private Audio raceFirstTwo(final Client first, final Client second,
                               final String videoId, final Quality quality,
                               final Diag diag, ResolveState st) {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            st.tried++;
            if (diag != null) diag.log("Probando ruta " + first.label + "…");
            long t0 = System.currentTimeMillis();
            Future<AttemptResult> f1 = pool.submit(
                    new java.util.concurrent.Callable<AttemptResult>() {
                        public AttemptResult call() throws Exception {
                            return tryClient(first, videoId, quality, diag);
                        }
                    });
            AttemptResult r1 = null;
            Exception e1 = null;
            boolean firstDone = false;
            try {
                r1 = f1.get(700, TimeUnit.MILLISECONDS);
                firstDone = true;
            } catch (TimeoutException te) {
                // sigue corriendo; se lanza la segunda
            } catch (Exception e) {
                firstDone = true;
                e1 = unwrap(e);
            }
            if (firstDone) {
                if (e1 != null)
                    return handleRouteError(first, e1, diag, st,
                            System.currentTimeMillis() - t0);
                return acceptRaceResult(first, r1, st,
                        System.currentTimeMillis() - t0);
            }
            st.tried++;
            if (diag != null)
                diag.log("Ruta " + first.label + " tarda; lanzando "
                        + second.label + " en paralelo…");
            long t1 = System.currentTimeMillis();
            Future<AttemptResult> f2 = pool.submit(
                    new java.util.concurrent.Callable<AttemptResult>() {
                        public AttemptResult call() throws Exception {
                            return tryClient(second, videoId, quality, diag);
                        }
                    });
            // Espera al primero que entregue audio; si uno falla, el otro sigue.
            AttemptResult r2 = null;
            Exception e2 = null;
            boolean done1 = false, done2 = false;
            while (!done1 || !done2) {
                if (!done1 && f1.isDone()) {
                    done1 = true;
                    try { r1 = f1.get(); } catch (Exception e) { e1 = unwrap(e); }
                    if (r1 != null && r1.audio != null) {
                        f2.cancel(true);
                        return acceptRaceResult(first, r1, st,
                                System.currentTimeMillis() - t0);
                    }
                }
                if (!done2 && f2.isDone()) {
                    done2 = true;
                    try { r2 = f2.get(); } catch (Exception e) { e2 = unwrap(e); }
                    if (r2 != null && r2.audio != null) {
                        f1.cancel(true);
                        return acceptRaceResult(second, r2, st,
                                System.currentTimeMillis() - t1);
                    }
                }
                if (!done1 || !done2) {
                    try { Thread.sleep(25); }
                    catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        f1.cancel(true); f2.cancel(true);
                        st.stop = true;
                        return null;
                    }
                }
            }
            st.raceSecondKnown = true;
            // Ninguna entregó: se registran ambas como en secuencial.
            Audio a = null;
            if (e1 != null) handleRouteError(first, e1, diag, st,
                    System.currentTimeMillis() - t0);
            else a = acceptRaceResult(first, r1, st, System.currentTimeMillis() - t0);
            if (a == null && !st.stop) {
                if (e2 != null) handleRouteError(second, e2, diag, st,
                        System.currentTimeMillis() - t1);
                else a = acceptRaceResult(second, r2, st,
                        System.currentTimeMillis() - t1);
            }
            return a;
        } finally {
            pool.shutdownNow();
        }
    }

    private static Exception unwrap(Exception e) {
        Throwable cause = e.getCause();
        return cause instanceof Exception ? (Exception) cause : e;
    }

    private Audio acceptRaceResult(Client c, AttemptResult r, ResolveState st,
                                   long latencyMs) {
        if (r == null) return null;
        r.latencyMs = latencyMs;
        if (r.audio != null) {
            st.fallbackClient = c;
            recordClient(c, true, false, latencyMs, "OK");
            return r.audio;
        }
        recordClient(c, false, r.botBlocked, latencyMs, r.detail);
        st.attempts.add(c.label + ": " + (r.detail.isEmpty()
                ? "no entregó audio directo" : r.detail));
        if (r.botBlocked) noteBotBlocked(c, st);
        return null;
    }

    /**
     * Verifica el enlace más allá de 1 MB cuando el archivo lo supera.
     * true = sirve completo (o no hacía falta / no se sabe el tamaño);
     * false = se corta (403/410) y queda marcado como limitado.
     */
    private boolean checkBeyond1Mb(Audio a, Diag diag) {
        if (a == null || a.live) return true;
        if (a.contentLength > 0 && a.contentLength <= 1048576L) {
            a.beyond1MbVerified = true;
            return true;
        }
        if (a.contentLength == 0) return true; // tamaño desconocido: no se finge
        try {
            int code;
            RangeProbe probe = rangeProbe;
            if (probe != null) {
                code = probe.probe(a.url, a.userAgent, 1048576L, 16384);
            } else {
                String res = probeRangeAt(a.url, 1048576L, 16384, a.userAgent);
                code = res.startsWith("HTTP ")
                        ? Integer.parseInt(res.substring(5).split(",")[0].trim()) : 0;
            }
            if (code >= 200 && code < 300) {
                a.beyond1MbVerified = true;
                a.limitedBeyond1Mb = false;
                return true;
            }
            a.limitedBeyond1Mb = true;
            if (diag != null)
                diag.log("⚠ " + a.client + ": enlace HTTP " + code
                        + " más allá de 1 MB (limitado)");
            return false;
        } catch (Exception e) {
            // Sonda caída por red: no se castiga la ruta ni se finge.
            if (diag != null)
                diag.log("· No se pudo verificar >1 MB en " + a.client
                        + " (" + e.getMessage() + ")");
            return true;
        }
    }


    // ---------- OMEGA ROUTER: descarga CLASSIC/HLS ----------

    /** Manifiesto HLS de una canción vía IOS_PRODUCER, o null. */
    public String resolveHlsManifest(String videoId, Diag diag) {
        for (Client c : audioClients()) {
            if (!"IOS_PRODUCER".equals(c.label)) continue;
            try {
                AttemptResult r = tryClient(c, videoId, Quality.AAC, diag);
                if (r.audio != null && r.audio.hlsManifestUrl != null
                        && !r.audio.hlsManifestUrl.isEmpty())
                    return r.audio.hlsManifestUrl;
                if (r.botBlocked) {
                    router.recordBotBlocked(OmegaRouter.Mechanism.HLS,
                            30 * 60_000L, "IOS_PRODUCER anti-bot al pedir HLS");
                    if (diag != null) diag.log("HLS: IOS_PRODUCER anti-bot, "
                            + "mecanismo enfriado; no se fuerza");
                }
            } catch (Exception e) {
                if (httpCodeOf(e) == 429) {
                    openCircuit(Math.max(retryAfterOf(e), 60_000L), "429");
                    router.recordBotBlocked(OmegaRouter.Mechanism.HLS,
                            5 * 60_000L, "HTTP 429 al pedir manifiesto HLS");
                }
                if (diag != null) diag.log("HLS: no se pudo pedir manifiesto ("
                        + e.getMessage() + ")");
            }
            return null;
        }
        return null;
    }

    /**
     * Descarga una canción a dest usando el OMEGA ROUTER: elige
     * CLASSIC o HLS por salud, valida integridad y si el mecanismo
     * elegido corta/trunca, respalda con el otro. ANDROID/IOS no
     * entran al router (relegados: cortan a 1 MB); si la resolución
     * solo dio una de esas rutas limitadas, se intenta HLS primero
     * pidiendo el manifiesto a IOS_PRODUCER.
     */
    public OmegaDownloader.Result downloadAudio(String videoId, Quality quality,
            java.io.File dest, OmegaDownloader.Progress progress,
            OmegaDownloader.CancelToken token, Diag diag) throws Exception {
        Audio audio = resolveAudio(videoId, quality, diag, false);
        boolean saver = quality == Quality.SAVER;
        boolean classicOk = audio.url != null && !"HLS".equals(audio.mechanism)
                && !audio.limitedBeyond1Mb;
        boolean hlsOk = audio.hlsManifestUrl != null
                && !audio.hlsManifestUrl.isEmpty();
        // Si solo hay ruta limitada y no hay manifiesto, pedirlo una vez.
        if (!hlsOk && !classicOk) {
            String manifest = resolveHlsManifest(videoId, diag);
            if (manifest != null) { audio.hlsManifestUrl = manifest; hlsOk = true; }
        }
        java.util.List<OmegaRouter.Mechanism> order = router.order(classicOk, hlsOk);
        if (order.isEmpty()) {
            // Todo enfriado o sin mecanismo completo: último recurso
            // honesto con lo que haya, sin fingir router.
            if (audio.url == null) throw new IllegalStateException(
                    "Sin mecanismo de entrega disponible (router enfriado)");
            order = new ArrayList<>();
            order.add("HLS".equals(audio.mechanism)
                    ? OmegaRouter.Mechanism.HLS : OmegaRouter.Mechanism.CLASSIC);
            if (diag != null) diag.log("Router: mecanismos enfriados; "
                    + "último recurso " + order.get(0));
        }
        Exception last = null;
        for (OmegaRouter.Mechanism mech : order) {
            if (token != null && token.cancelled()) {
                OmegaDownloader.Result r = new OmegaDownloader.Result();
                r.cancelled = true;
                r.file = new java.io.File(dest.getParentFile(),
                        dest.getName() + ".part");
                r.bytes = r.file.exists() ? r.file.length() : 0;
                return r;
            }
            long t0 = System.currentTimeMillis();
            try {
                if (diag != null) diag.log("Router elige " + mech
                        + " (" + router.diagnosticsText() + ")");
                OmegaDownloader.Result r;
                boolean integrity;
                if (mech == OmegaRouter.Mechanism.HLS) {
                    if (audio.hlsManifestUrl == null
                            || audio.hlsManifestUrl.isEmpty()) {
                        String manifest = resolveHlsManifest(videoId, diag);
                        if (manifest == null) throw new IllegalStateException(
                                "HLS sin manifiesto para esta canción");
                        audio.hlsManifestUrl = manifest;
                    }
                    OmegaHls.Result hr = hlsClient.download(
                            audio.hlsManifestUrl, dest, saver, progress,
                            token, audio.userAgent);
                    r = new OmegaDownloader.Result();
                    r.file = hr.file; r.bytes = hr.bytes;
                    r.complete = hr.complete; r.cancelled = hr.cancelled;
                    r.resumed = hr.resumed;
                    integrity = hr.integrityOk;
                    if (diag != null) diag.log("HLS itag " + hr.itag + ": "
                            + hr.segmentsDone + "/" + hr.segments
                            + " segmentos, " + hr.bytes + " bytes");
                } else {
                    r = OmegaDownloader.download(audio.url, dest, 0, progress,
                            audio.userAgent, token);
                    integrity = r.complete && OmegaRouter.validateIntegrity(
                            r.bytes, audio.contentLength);
                }
                long ms = System.currentTimeMillis() - t0;
                if (r.cancelled) return r;
                if (r.complete && integrity) {
                    router.recordSuccess(mech, ms, true, "descarga completa");
                    persistState();
                    return r;
                }
                // Cortó o truncó: registrar y respaldar con el otro.
                router.recordSuccess(mech, ms, false,
                        "descarga incompleta (" + r.bytes + " bytes)");
                persistState();
                last = new IllegalStateException(mech + " incompleto ("
                        + r.bytes + " bytes)");
                if (diag != null) diag.log("⚠ " + mech + " cortó/truncó; "
                        + "respaldo con el otro mecanismo");
                // El .part del mecanismo que cortó no sirve al otro.
                java.io.File part = new java.io.File(dest.getParentFile(),
                        dest.getName() + ".part");
                if (part.exists()) part.delete();
                java.io.File meta = new java.io.File(part.getPath() + ".meta");
                if (meta.exists()) meta.delete();
                java.io.File hmeta = new java.io.File(part.getPath() + ".hlsmeta");
                if (hmeta.exists()) hmeta.delete();
            } catch (Exception e) {
                long ms = System.currentTimeMillis() - t0;
                last = e;
                int code = httpCodeOf(e);
                if (code == 429) {
                    openCircuit(Math.max(retryAfterOf(e), 60_000L), "429");
                    router.recordBotBlocked(mech, 5 * 60_000L,
                            "HTTP 429 en descarga " + mech);
                    persistState();
                    throw e; // 429: parar, no probar el otro en bucle
                }
                router.recordFailure(mech, ms, String.valueOf(e.getMessage()));
                persistState();
                if (diag != null) diag.log("✗ " + mech + " falló ("
                        + e.getMessage() + "); respaldo si queda mecanismo");
                java.io.File part = new java.io.File(dest.getParentFile(),
                        dest.getName() + ".part");
                if (part.exists()) part.delete();
            }
        }
        throw last != null ? last
                : new IllegalStateException("Ningún mecanismo completó la descarga");
    }

    /** Precarga independiente y cancelable de la siguiente canción. */
    public static final class PreloadHandle {
        private final OmegaDownloader.SimpleCancelToken token =
                new OmegaDownloader.SimpleCancelToken();
        private volatile Future<OmegaDownloader.Result> future;
        public void cancel() {
            token.cancel();
            Future<OmegaDownloader.Result> f = future;
            if (f != null) f.cancel(true);
        }
        public boolean cancelled() { return token.cancelled(); }
        public OmegaDownloader.Result await() throws Exception {
            try { return future.get(); }
            catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof Exception) throw (Exception) cause;
                throw e;
            }
        }
    }

    /**
     * Precarga en hilo propio (no bloquea la que suena). Cancelable:
     * si la precarga amenaza la reproducción, la app la cancela y el
     * .part queda reanudable por segmento/trozo.
     */
    public PreloadHandle preloadAudio(final String videoId, final Quality quality,
            final java.io.File dest, final OmegaDownloader.Progress progress,
            final Diag diag) {
        final PreloadHandle handle = new PreloadHandle();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        handle.future = pool.submit(
                new java.util.concurrent.Callable<OmegaDownloader.Result>() {
                    public OmegaDownloader.Result call() throws Exception {
                        try {
                            return downloadAudio(videoId, quality, dest,
                                    progress, handle.token, diag);
                        } finally {
                            pool.shutdown();
                        }
                    }
                });
        return handle;
    }

    /** Olvida el enlace guardado de una canción (falló al validar o sonar). */
    public void invalidateAudio(String videoId, Quality quality) {
        String cacheKey = videoId + "|" + quality;
        synchronized (audioCache) {
            audioCache.remove(cacheKey);
            audioCacheAt.remove(cacheKey);
        }
    }

    /**
     * Resultado real al sonar: éxito refuerza la ruta; fallo del reproductor
     * baja su puntaje pero NUNCA la enfría (enfriar es solo por anti-bot).
     */
    public void markPlaybackResult(String clientName, boolean success) {
        if (clientName == null) return;
        for (Client c : audioClients()) {
            if (c.label.equals(clientName) || c.name.equals(clientName)) {
                synchronized (c) {
                    if (success) {
                        c.ok++;
                        c.cooldownUntil = 0;
                        c.lastSuccessAt = System.currentTimeMillis();
                    } else {
                        c.fail++;
                        c.lastFailureAt = System.currentTimeMillis();
                    }
                }
                persistState();
                return;
            }
        }
    }

    /**
     * Valida el enlace con una petición parcial usando la misma identidad
     * (User-Agent) del cliente que lo resolvió. Devuelve el código HTTP;
     * 403/410 = esa ruta rechazó el enlace, no que la canción esté muerta.
     */
    public int validateAudio(Audio a) throws Exception {
        if (a == null || a.url == null) return -1;
        if (a.live) return 200;
        HttpURLConnection c = (HttpURLConnection) new URL(a.url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("Range", "bytes=0-32767");
        c.setRequestProperty("Accept-Encoding", "gzip");
        if (a.userAgent != null && !a.userAgent.isEmpty())
            c.setRequestProperty("User-Agent", a.userAgent);
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 400 ? c.getInputStream() : c.getErrorStream();
            if (in != null) try (InputStream is = in) {
                byte[] buf = new byte[8192];
                long read = 0;
                int n;
                while ((n = is.read(buf)) > 0) { read += n; if (read >= 32768) break; }
            }
            return code;
        } finally { c.disconnect(); }
    }

    /** Código HTTP al pedir más allá de 1 MB; -2 si no hacía falta. */
    public int validateBeyond1Mb(Audio a) throws Exception {
        if (a == null || a.url == null) return -1;
        if (a.live || (a.contentLength > 0 && a.contentLength <= 1048576L))
            return -2;
        String res = probeRangeAt(a.url, 1048576L, 16384, a.userAgent);
        return res.startsWith("HTTP ")
                ? Integer.parseInt(res.substring(5).split(",")[0].trim()) : 0;
    }

    /**
     * Parsea un signatureCipher/cipher de InnerTube a un mapa con
     * valores decodificados. El descifrado en sí lo hace el solver
     * enchufable o el parser propio OmegaSignature.
     */
    public static Map<String, String> parseSignatureCipher(String cipher) {
        Map<String, String> out = new LinkedHashMap<>();
        if (cipher == null || cipher.isEmpty()) return out;
        for (String pair : cipher.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq);
            String v = pair.substring(eq + 1);
            try { v = URLDecoder.decode(v, "UTF-8"); }
            catch (Exception ignored) { }
            out.put(k, v);
        }
        return out;
    }

    /** Valor del parámetro n de una URL, o null si no trae. */
    public static String extractNParam(String url) {
        if (url == null) return null;
        Matcher m = Pattern.compile("[?&]n=([^&]+)").matcher(url);
        if (!m.find()) return null;
        try { return URLDecoder.decode(m.group(1), "UTF-8"); }
        catch (Exception e) { return m.group(1); }
    }

    private String decipherSignatureValue(String signature) {
        JsChallengeSolver solver = jsSolver;
        if (solver != null) {
            try {
                String out = solver.decipherSignature(signature);
                if (out != null && !out.isEmpty()) return out;
            } catch (Exception ignored) { }
        }
        String js = signaturePlayerJs;
        if (js != null && !js.isEmpty())
            return OmegaSignature.decipherWithPlayerJs(signature, js);
        return null;
    }

    private String transformNValue(String n) {
        JsChallengeSolver solver = jsSolver;
        if (solver == null) return null;
        try {
            String out = solver.transformN(n);
            return out != null && !out.isEmpty() && !out.equals(n) ? out : null;
        } catch (Exception ignored) { return null; }
    }

    private static String replaceQueryParam(String url, String param, String value) {
        try {
            String encoded = URLEncoder.encode(value, "UTF-8");
            Pattern pat = Pattern.compile("([?&]" + param + "=)[^&]*");
            Matcher m = pat.matcher(url);
            if (m.find()) return m.replaceFirst("$1" + Matcher.quoteReplacement(encoded));
            return url + (url.contains("?") ? "&" : "?") + param + "=" + encoded;
        } catch (Exception e) {
            return url;
        }
    }

    /** Petición player cruda con un cliente por etiqueta/nombre. */
    private Object playerResponseRaw(String clientLabel, String videoId)
            throws Exception {
        Client found = null;
        for (Client c : audioClients())
            if (c.label.equals(clientLabel) || c.name.equals(clientLabel)) {
                found = c;
                break;
            }
        if (found == null) found = audioClients().get(0);
        return playerRequest(found, videoId);
    }

    private Object playerRequest(Client c, String videoId) throws Exception {
        StringBuilder client = new StringBuilder();
        client.append("{\"clientName\":\"").append(c.name)
              .append("\",\"clientVersion\":\"").append(c.version)
              .append("\",\"hl\":\"es\",\"gl\":\"MX\",\"utcOffsetMinutes\":-360");
        if (c.extra != null && !c.extra.isEmpty())
            client.append(',').append(c.extra);
        if (visitorData != null)
            client.append(",\"visitorData\":\"").append(Json.esc(visitorData)).append("\"");
        client.append("}");
        StringBuilder body = new StringBuilder();
        body.append("{\"context\":{\"client\":").append(client).append("}")
            .append(",\"videoId\":\"").append(Json.esc(videoId)).append("\"")
            .append(",\"playbackContext\":{\"contentPlaybackContext\":"
                    + "{\"html5Preference\":\"HTML5_PREF_WANTS\"}}")
            .append(",\"racyCheckOk\":true,\"contentCheckOk\":true");
        PoTokenProvider provider = poTokenProvider;
        if (provider != null) {
            try {
                String token = provider.poToken(videoId, c.label);
                if (token != null && !token.isEmpty())
                    body.append(",\"serviceIntegrityDimensions\":{\"poToken\":\"")
                        .append(Json.esc(token)).append("\"}");
            } catch (Exception ignored) { }
        }
        body.append("}");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", c.ua);
        h.put("X-YouTube-Client-Name", c.clientId);
        h.put("X-YouTube-Client-Version", c.version);
        h.put("Origin", "https://www.youtube.com");
        if (visitorData != null) h.put("X-Goog-Visitor-Id", visitorData);
        String url = YT + "player?prettyPrint=false"
                + (c.key.isEmpty() ? "" : "&key=" + c.key);
        return post(url, body.toString(), h);
    }

    private AttemptResult tryClient(Client c, String videoId, Quality quality,
                                    Diag diag) throws Exception {
        AttemptResult result = new AttemptResult();
        Object resp = playerRequest(c, videoId);
        String status = Json.str(Json.path(resp, "playabilityStatus", "status"));
        String reason = Json.str(Json.path(resp, "playabilityStatus", "reason"));
        String reasonLow = reason == null ? "" : reason.toLowerCase();
        result.poTokenRequired = reasonLow.contains("po token")
                || reasonLow.contains("proof of origin")
                || reasonLow.contains("potoken");
        result.sabr = Json.str(Json.path(resp, "streamingData",
                "serverAbrStreamingUrl")) != null;
        if (!"OK".equals(status)) {
            String r = reason == null ? "" : reason;
            result.botBlocked = "LOGIN_REQUIRED".equals(status)
                    || reasonLow.contains("bot")
                    || reasonLow.contains("inicia sesión");
            result.detail = "respondió " + status
                    + (r.isEmpty() ? "" : " (" + r + ")")
                    + (result.poTokenRequired
                            ? " [falta PO token: conecta un PoTokenProvider]" : "")
                    + (result.botBlocked ? " [anti-bot, enfriado 30 min]" : "");
            if (diag != null) diag.log("✗ " + c.label + " " + result.detail);
            return result;
        }
        String hls = Json.str(Json.path(resp, "streamingData", "hlsManifestUrl"));
        boolean isLive = Boolean.TRUE.equals(Json.path(resp, "videoDetails", "isLiveContent"))
                || Boolean.TRUE.equals(Json.path(resp, "videoDetails", "isLive"));
        List<Object> formats = Json.arr(Json.path(resp, "streamingData", "adaptiveFormats"));
        if (formats == null) formats = new ArrayList<>();
        List<Audio> options = new ArrayList<>();
        int ciphered = 0;
        for (Object fo : formats) {
            String mime = Json.str(fo, "mimeType");
            if (mime == null || !mime.startsWith("audio")) continue;
            Audio a = parseAudioFormat(fo, c, isLive);
            if (a == null) {
                String cipher = Json.str(fo, "signatureCipher");
                if (cipher == null) cipher = Json.str(fo, "cipher");
                if (cipher != null && parseSignatureCipher(cipher).containsKey("s"))
                    ciphered++;
                continue;
            }
            options.add(a);
        }
        Audio best = pickFormat(options, quality);
        if (best != null && hls != null) best.hlsManifestUrl = hls;
        if (best == null && hls != null) {
            best = new Audio();
            best.url = hls; best.hlsManifestUrl = hls;
            best.client = c.label; best.userAgent = c.ua;
            best.mime = "application/x-mpegURL"; best.live = isLive;
            best.mechanism = "HLS";
        }
        result.cipheredFormats = ciphered;
        if (best == null) {
            if (result.sabr) {
                result.detail = "YouTube entregó solo SABR en esta ruta"
                        + (result.poTokenRequired || poTokenProvider == null
                                ? " (sin PO token / sin cliente directo; "
                                        + "conecta un PoTokenProvider o usa otra ruta)"
                                : " (SABR no implementado; usa otra ruta)");
            } else if (ciphered > 0) {
                result.detail = "sin audio directo; " + ciphered + " formatos con "
                        + "signatureCipher (requiere descifrado: conecta un "
                        + "solver JS o el parser de firma)";
            } else if (result.poTokenRequired) {
                result.detail = "falta PO token en esta ruta";
            } else {
                result.detail = "sin audio directo";
            }
            if (diag != null) diag.log("✗ " + c.label + ": " + result.detail);
            return result;
        }
        result.audio = best;
        if (diag != null) {
            diag.log("✓ " + c.label + " entregó audio "
                    + (best.live && best.bitrate == 0 ? "en vivo (HLS)"
                       : (best.bitrate / 1000) + " kbps (" + best.mime.split(";")[0] + ")")
                    + (best.deciphered ? " descifrado" : "")
                    + (best.trackName.isEmpty() ? "" : " · " + best.trackName));
            if (extractNParam(best.url) != null && !best.deciphered)
                diag.log("⚠ " + c.label + ": enlace con parámetro n sin descifrar"
                        + " (puede frenar la descarga; se entrega tal cual)");
            if (ciphered > 0)
                diag.log("· " + c.label + ": además " + ciphered
                        + " formatos requieren descifrado (saltados)");
            if (result.sabr)
                diag.log("· " + c.label + ": la respuesta también traía SABR; "
                        + "se usa el enlace directo");
            if (best.hlsManifestUrl != null && !best.hlsManifestUrl.isEmpty()
                    && !"HLS".equals(best.mechanism))
                diag.log("· " + c.label + ": también trae manifiesto HLS "
                        + "(respaldo del OMEGA ROUTER)");
        }
        return result;
    }

    /** Parsea un formato de audio, descifrando si hay solver/parser. */
    private Audio parseAudioFormat(Object fo, Client c, boolean isLive) {
        String mime = Json.str(fo, "mimeType");
        String u = Json.str(fo, "url");
        boolean deciphered = false;
        if (u == null) {
            String cipher = Json.str(fo, "signatureCipher");
            if (cipher == null) cipher = Json.str(fo, "cipher");
            if (cipher == null) return null;
            Map<String, String> parts = parseSignatureCipher(cipher);
            String sig = parts.get("s");
            String base = parts.get("url");
            if (sig == null || base == null) return null;
            String solved = decipherSignatureValue(sig);
            if (solved == null) return null;
            String sp = parts.get("sp");
            if (sp == null || sp.isEmpty()) sp = "sig";
            u = replaceQueryParam(base, sp, solved);
            deciphered = true;
        }
        String n = extractNParam(u);
        if (n != null) {
            String transformed = transformNValue(n);
            if (transformed != null) {
                u = replaceQueryParam(u, "n", transformed);
                deciphered = true;
            }
        }
        Audio a = new Audio();
        a.url = u; a.client = c.label; a.userAgent = c.ua; a.mime = mime;
        a.live = isLive;
        a.deciphered = deciphered;
        a.bitrate = longField(fo, "bitrate");
        a.itag = (int) longField(fo, "itag");
        a.contentLength = longField(fo, "contentLength");
        if (a.contentLength == 0) {
            String cl = Json.str(fo, "contentLength");
            if (cl != null) {
                try { a.contentLength = Long.parseLong(cl); }
                catch (Exception ignored) { }
            }
        }
        String approx = Json.str(fo, "approxDurationMs");
        if (approx != null) {
            try { a.approxDurationMs = Long.parseLong(approx); }
            catch (Exception ignored) { }
        }
        a.audioSampleRate = (int) longField(fo, "audioSampleRate");
        if (a.audioSampleRate == 0) {
            String sr = Json.str(fo, "audioSampleRate");
            if (sr != null) {
                try { a.audioSampleRate = Integer.parseInt(sr); }
                catch (Exception ignored) { }
            }
        }
        a.audioChannels = (int) longField(fo, "audioChannels");
        Object loud = Json.get(fo, "loudnessDb");
        if (loud instanceof Number) {
            a.loudnessDb = ((Number) loud).doubleValue();
            a.hasLoudness = true;
        }
        Object track = Json.get(fo, "audioTrack");
        if (track != null) {
            String id = Json.str(track, "id");
            String name = Json.str(track, "displayName");
            a.trackId = id == null ? "" : id;
            a.trackName = name == null ? "" : name;
            a.defaultTrack = Boolean.TRUE.equals(Json.get(track, "isDefault"));
            if (!a.trackId.isEmpty()) {
                String lang = a.trackId.split("[._-]")[0];
                if (lang.length() >= 2 && lang.length() <= 3)
                    a.languageCode = lang;
            }
            String low = a.trackName.toLowerCase();
            a.descriptiveTrack = low.contains("descriptiv")
                    || low.contains("audio description");
            a.dubbedTrack = low.contains("dubbed") || low.contains("doblado")
                    || low.contains("doblaje");
            a.originalTrack = low.contains("original")
                    || (a.defaultTrack && !a.dubbedTrack && !a.descriptiveTrack);
        }
        a.expiresAtMs = parseExpire(u);
        return a;
    }

    private static long longField(Object o, String key) {
        Object v = Json.get(o, key);
        return v instanceof Number ? ((Number) v).longValue() : 0;
    }

    /**
     * Elige formato por calidad prefiriendo pista original/default
     * sobre doblada/descriptiva a igualdad razonable de bitrate.
     */
    static Audio pickFormat(List<Audio> options, Quality quality) {
        if (options.isEmpty()) return null;
        List<Audio> pool = new ArrayList<>();
        for (Audio a : options) {
            boolean opus = a.mime.contains("webm") || a.mime.contains("opus");
            boolean aac = a.mime.contains("mp4") || a.mime.contains("aac");
            if (quality == Quality.AAC && !aac) continue;
            if (quality == Quality.OPUS && !opus) continue;
            if (quality == Quality.SAVER && a.bitrate < 40_000) continue;
            pool.add(a);
        }
        if (pool.isEmpty())
            return quality == Quality.AUTO ? null : pickFormat(options, Quality.AUTO);
        Audio best = null;
        for (Audio a : pool) {
            if (best == null || betterFormat(a, best, quality)) best = a;
        }
        return best;
    }

    private static int trackPenalty(Audio a) {
        int penalty = 0;
        if (a.descriptiveTrack) penalty += 120_000;
        if (a.dubbedTrack) penalty += 80_000;
        if (!a.trackId.isEmpty() && !a.defaultTrack && !a.originalTrack)
            penalty += 30_000;
        return penalty;
    }

    private static boolean betterFormat(Audio a, Audio best, Quality quality) {
        if (quality == Quality.SAVER) {
            int pa = trackPenalty(a), pb = trackPenalty(best);
            if (pa != pb) return pa < pb;
            return a.bitrate < best.bitrate;
        }
        if (quality == Quality.AUTO) {
            boolean aOpus = a.mime.contains("webm") || a.mime.contains("opus");
            boolean bOpus = best.mime.contains("webm") || best.mime.contains("opus");
            long scoreA = a.bitrate - trackPenalty(a) + (aOpus ? 5_000 : 0);
            long scoreB = best.bitrate - trackPenalty(best) + (bOpus ? 5_000 : 0);
            return scoreA > scoreB;
        }
        return a.bitrate - trackPenalty(a) > best.bitrate - trackPenalty(best);
    }

    private static long parseExpire(String url) {
        Matcher m = Pattern.compile("[?&]expire=(\\d+)").matcher(url);
        if (m.find()) {
            try { return Long.parseLong(m.group(1)) * 1000L; } catch (Exception ignored) { }
        }
        return 0;
    }

    /**
     * Diagnóstico: prueba cada cliente por separado y reporta en llano.
     * Es explícito (auto-prueba), así que prueba también enfriados;
     * solo se detiene ante HTTP 429 para no quemar la IP.
     */
    public List<String> diagnoseAudio(String videoId) {
        List<String> out = new ArrayList<>();
        for (Client c : orderedClients()) {
            long t0 = System.currentTimeMillis();
            try {
                AttemptResult r = tryClient(c, videoId, Quality.AAC, null);
                long ms = System.currentTimeMillis() - t0;
                recordClient(c, r.audio != null, r.botBlocked, ms,
                        r.audio != null ? "OK" : r.detail);
                out.add(c.label + ": " + (r.audio != null
                        ? "OK, " + (r.audio.bitrate / 1000) + " kbps "
                          + r.audio.mime.split(";")[0] + " en " + ms + " ms"
                        : r.detail + " (" + ms + " ms)"));
            } catch (Exception e) {
                long ms = System.currentTimeMillis() - t0;
                boolean network = isNetworkError(e);
                if (!network)
                    recordClient(c, false, httpCodeOf(e) == 429, ms,
                            String.valueOf(e.getMessage()));
                out.add(c.label + ": error " + e.getMessage() + " (" + ms + " ms)");
                if (httpCodeOf(e) == 429) {
                    out.add("Diagnóstico detenido: HTTP 429 (cortacircuitos).");
                    break;
                }
            }
        }
        return out;
    }

    /**
     * Salud de rutas: prueba cada cliente (también los enfriados, en
     * orden de tier) y reporta una línea por ruta con causa y ms.
     * Si una ruta responde, su enfriamiento se limpia. Solo se
     * detiene ante HTTP 429.
     */
    public List<String> healthCheck(String videoId) {
        List<String> out = new ArrayList<>();
        if (videoId == null || videoId.trim().isEmpty()) {
            out.add("Salud de rutas: falta el videoId de una canción para probar.");
            return out;
        }
        List<Client> clients = new ArrayList<>(audioClients());
        Collections.sort(clients, new Comparator<Client>() {
            public int compare(Client a, Client b) {
                int tier = Integer.compare(clientTier(a.label), clientTier(b.label));
                if (tier != 0) return tier;
                return Integer.compare(b.score(), a.score());
            }
        });
        out.add("Salud de rutas (probadas contra " + videoId + "):");
        List<String> goodNow = new ArrayList<>();
        for (Client c : clients) {
            long now = System.currentTimeMillis();
            boolean wasCooled;
            synchronized (c) { wasCooled = c.cooldownUntil > now; }
            long cooledMinutes = 0;
            if (wasCooled) {
                synchronized (c) {
                    cooledMinutes = Math.max(1,
                            (c.cooldownUntil - now + 59_999) / 60_000);
                }
            }
            long t0 = System.currentTimeMillis();
            try {
                AttemptResult r = tryClient(c, videoId, Quality.AAC, null);
                long ms = System.currentTimeMillis() - t0;
                recordClient(c, r.audio != null, r.botBlocked, ms,
                        r.audio != null ? "OK" : r.detail);
                if (r.audio != null) {
                    goodNow.add(c.label);
                    out.add(c.label + ": OK · "
                            + (r.audio.live && r.audio.bitrate == 0 ? "en vivo (HLS)"
                               : (r.audio.bitrate / 1000) + " kbps "
                                       + r.audio.mime.split(";")[0])
                            + " · " + ms + " ms"
                            + (wasCooled ? " · enfriamiento limpio ✓" : ""));
                } else {
                    out.add(c.label + ": fallo · "
                            + (r.detail.isEmpty()
                               ? "no entregó audio directo" : r.detail)
                            + " · " + ms + " ms"
                            + (wasCooled && !r.botBlocked
                               ? " · sigue enfriado (~" + cooledMinutes + " min)" : ""));
                }
            } catch (Exception e) {
                long ms = System.currentTimeMillis() - t0;
                boolean network = isNetworkError(e);
                if (!network)
                    recordClient(c, false, httpCodeOf(e) == 429, ms,
                            String.valueOf(e.getMessage()));
                out.add(c.label + ": fallo · "
                        + (network ? "red (" + e.getMessage() + ")"
                                   : "error " + e.getMessage())
                        + " · " + ms + " ms"
                        + (wasCooled ? " · enfriado (~" + cooledMinutes + " min)" : ""));
                if (httpCodeOf(e) == 429) {
                    out.add("Salud de rutas detenida: HTTP 429 (cortacircuitos).");
                    break;
                }
            }
        }
        out.add(goodNow.isEmpty()
                ? "Rutas buenas ahora: ninguna entregó audio en esta prueba."
                : "Rutas buenas ahora: " + String.join(", ", goodNow) + ".");
        return out;
    }

    /** Auto-prueba completa para la app: búsqueda, radio, audio y clientes. */
    public List<String> selfTest() {
        List<String> out = new ArrayList<>();
        String seedId = null, seedTitle = "";
        try {
            long t0 = System.currentTimeMillis();
            List<Item> songs = search("odisseo", "song");
            out.add("Búsqueda: " + (songs.isEmpty() ? "sin resultados ✗"
                    : songs.size() + " canciones ✓") + " en "
                    + (System.currentTimeMillis() - t0) + " ms");
            if (!songs.isEmpty()) { seedId = songs.get(0).id; seedTitle = songs.get(0).title; }
        } catch (Exception e) { out.add("Búsqueda: falló ✗ (" + e.getMessage() + ")"); }
        if (seedId != null) {
            try {
                List<Item> radio = radio(seedId);
                out.add("Radio desde «" + seedTitle + "»: " + radio.size() + " canciones "
                        + (radio.size() >= 10 ? "✓" : "✗"));
            } catch (Exception e) { out.add("Radio: falló ✗ (" + e.getMessage() + ")"); }
            try {
                Audio a = resolveAudio(seedId, Quality.AAC, null, true);
                int code = validateAudio(a);
                out.add("Audio: " + a.client + ", " + (a.bitrate / 1000) + " kbps, enlace HTTP "
                        + code + (code >= 200 && code < 300 ? " ✓" : " ✗"));
            } catch (Exception e) { out.add("Audio: falló ✗ (" + e.getMessage() + ")"); }
            try {
                Audio a = resolveAudio(seedId, Quality.AAC, null, false);
                String beyond = probeRangeAt(a.url, 1048576, 16384, a.userAgent);
                out.add("Audio más allá de 1 MB: " + beyond
                        + (beyond.startsWith("HTTP 20") ? " ✓" : " ✗ (límite sin descifrado)"));
            } catch (Exception e) {
                out.add("Audio más allá de 1 MB: falló ✗ (" + e.getMessage()
                        + ") — límite sin descifrado de firma/freno");
            }
            out.add("Clientes uno por uno:");
            out.addAll(diagnoseAudio(seedId));
        }
        out.add("Config de clientes: versión " + configVersion);
        return out;
    }

    /** Petición parcial para confirmar que un enlace de audio responde. */
    public static String probeRange(String url, int bytes) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try { return probeRangeOnce(url, bytes); }
            catch (Exception e) { last = e; Thread.sleep(600L * (attempt + 1)); }
        }
        throw last;
    }

    /** Petición parcial desde un desplazamiento (detecta el límite de ~1 MB). */
    public static String probeRangeAt(String url, long from, int bytes) throws Exception {
        return probeRangeAt(url, from, bytes,
                "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip");
    }

    public static String probeRangeAt(String url, long from, int bytes, String userAgent)
            throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Range", "bytes=" + from + "-" + (from + bytes - 1));
        if (userAgent != null && !userAgent.isEmpty())
            c.setRequestProperty("User-Agent", userAgent);
        int code = c.getResponseCode();
        long read = 0;
        InputStream in = code >= 200 && code < 400 ? c.getInputStream() : c.getErrorStream();
        if (in != null) try (InputStream is = in) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) { read += n; if (read >= bytes) break; }
        } finally { c.disconnect(); }
        return "HTTP " + code + ", " + read + " bytes";
    }

    private static String probeRangeOnce(String url, int bytes) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Range", "bytes=0-" + (bytes - 1));
        c.setRequestProperty("User-Agent",
                "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip");
        int code = c.getResponseCode();
        long read = 0;
        InputStream in = code >= 200 && code < 400 ? c.getInputStream() : c.getErrorStream();
        if (in != null) try (InputStream is = in) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) { read += n; if (read >= bytes) break; }
        } finally { c.disconnect(); }
        return "HTTP " + code + ", " + read + " bytes";
    }

    // ---------- limpieza de respuestas ----------
    private Page pageFrom(Object resp, String filter) {
        Page p = new Page();
        p.sections = parseSections(resp);
        Map<String, Item> byKey = new LinkedHashMap<>();
        if (!p.sections.isEmpty()) {
            for (Section s : p.sections)
                for (Item it : s.items) byKey.putIfAbsent(it.key(), it);
        } else {
            for (Item it : parseItems(resp)) byKey.putIfAbsent(it.key(), it);
        }
        p.items = new ArrayList<>(byKey.values());
        if (filter != null) {
            p.items.removeIf(it -> !filter.equals(it.type)
                    && !(filter.equals("song") && it.type.equals("episode")));
            for (Section s : p.sections)
                s.items.removeIf(it -> !filter.equals(it.type));
            p.sections.removeIf(s -> s.items.isEmpty());
        }
        p.continuation = extractContinuation(resp);
        return p;
    }

    /** Secciones (shelves) con título: artista/inicio/explorar ordenados. */
    private List<Section> parseSections(Object resp) {
        List<Section> out = new ArrayList<>();
        for (String shelfKey : new String[]{"musicShelfRenderer",
                "musicCarouselShelfRenderer", "musicCardShelfRenderer"}) {
            List<Object> shelves = new ArrayList<>();
            Json.findAll(resp, shelfKey, shelves);
            for (Object shelf : shelves) {
                String title = "";
                Object header = Json.findFirst(shelf, "musicCarouselShelfBasicHeaderRenderer");
                if (header != null) title = Json.runsText(Json.get(header, "title"));
                if (title.isEmpty()) title = Json.runsText(Json.get(shelf, "title"));
                List<Item> items = parseItems(shelf);
                if (items.isEmpty()) continue;
                Section s = new Section();
                s.title = title.isEmpty() ? ("episode".equals(items.get(0).type) ? "Episodios" : items.get(0).playable() ? "Canciones" : "Más") : title;
                Map<String, Item> dedup = new LinkedHashMap<>();
                for (Item it : items) {
                    it.section = s.title;
                    dedup.putIfAbsent(it.key(), it);
                }
                s.items = new ArrayList<>(dedup.values());
                out.add(s);
            }
        }
        // Quita secciones repetidas (misma cabecera y primer elemento)
        List<Section> dedup = new ArrayList<>();
        Set<String> seenSec = new HashSet<>();
        for (Section sec : out) {
            String k = sec.title + "|" + (sec.items.isEmpty() ? "" : sec.items.get(0).key());
            if (seenSec.add(k)) dedup.add(sec);
        }
        return dedup;
    }

    private static String extractContinuation(Object resp) {
        // Prioridad: item de continuación del shelf (playlist), radio, shelf.
        List<Object> items = new ArrayList<>();
        Json.findAll(resp, "continuationItemRenderer", items);
        for (Object it : items) {
            String token = Json.str(Json.path(it, "continuationEndpoint",
                    "continuationCommand", "token"));
            if (token != null && token.length() > 20) return token;
        }
        for (String key : new String[]{"nextRadioContinuationData", "nextContinuationData"}) {
            List<Object> found = new ArrayList<>();
            Json.findAll(resp, key, found);
            for (Object c : found) {
                String token = Json.str(c, "continuation");
                if (token != null && token.length() > 20) return token;
            }
        }
        List<Object> cmds = new ArrayList<>();
        Json.findAll(resp, "continuationCommand", cmds);
        for (Object c : cmds) {
            String token = Json.str(c, "token");
            if (token != null && token.length() > 20) return token;
        }
        return null;
    }

    private List<Item> parseItems(Object resp) {
        Map<String, Item> byKey = new LinkedHashMap<>();
        List<Object> responsive = new ArrayList<>();
        Json.findAll(resp, "musicResponsiveListItemRenderer", responsive);
        for (Object r : responsive) {
            Item it = fromResponsive(r);
            if (it != null) byKey.putIfAbsent(it.key(), it);
        }
        List<Object> multiRow = new ArrayList<>();
        Json.findAll(resp, "musicMultiRowListItemRenderer", multiRow);
        for (Object r : multiRow) {
            Item it = fromMultiRow(r);
            if (it != null) byKey.putIfAbsent(it.key(), it);
        }
        List<Object> twoRow = new ArrayList<>();
        Json.findAll(resp, "musicTwoRowItemRenderer", twoRow);
        for (Object r : twoRow) {
            Item it = fromTwoRow(r);
            if (it != null) byKey.putIfAbsent(it.key(), it);
        }
        return new ArrayList<>(byKey.values());
    }

    private Item fromResponsive(Object r) {
        Item it = new Item();
        List<Object> cols = Json.arr(Json.get(r, "flexColumns"));
        List<String> texts = new ArrayList<>();
        if (cols != null) for (Object col : cols) {
            Object renderer = Json.get(col, "musicResponsiveListItemFlexColumnRenderer");
            texts.add(Json.runsText(Json.get(renderer, "text")));
        }
        if (!texts.isEmpty()) it.title = texts.get(0);
        if (texts.size() > 1) it.subtitle = texts.get(1);
        List<Object> fixed = Json.arr(Json.get(r, "fixedColumns"));
        if (fixed != null && !fixed.isEmpty()) {
            Object renderer = Json.get(fixed.get(0), "musicResponsiveListItemFixedColumnRenderer");
            it.duration = Json.runsText(Json.get(renderer, "text"));
        }
        if (it.duration.isEmpty()) it.duration = extractDuration(it.subtitle);
        it.thumb = bestThumb(Json.path(r, "thumbnail", "musicThumbnailRenderer",
                "thumbnail", "thumbnails"));
        it.explicit = hasExplicitBadge(r);
        it.live = hasLiveBadge(r);

        it.id = Json.str(Json.path(r, "playlistItemData", "videoId"));
        if (it.id == null) {
            Object watch = Json.findFirst(r, "watchEndpoint");
            it.id = Json.str(watch, "videoId");
        }
        Object browse = Json.path(r, "navigationEndpoint", "browseEndpoint");
        if (browse != null) {
            it.browseId = Json.str(browse, "browseId");
            String pageType = Json.str(Json.path(browse,
                    "browseEndpointContextSupportedConfigs",
                    "browseEndpointContextMusicConfig", "pageType"));
            it.type = typeFromPageType(pageType, it.browseId);
        }
        finishItem(it);
        return valid(it) ? it : null;
    }

    private Item fromTwoRow(Object r) {
        Item it = new Item();
        it.title = Json.runsText(Json.get(r, "title"));
        it.subtitle = Json.runsText(Json.get(r, "subtitle"));
        it.duration = extractDuration(it.subtitle);
        it.thumb = bestThumb(Json.path(r, "thumbnailRenderer", "musicThumbnailRenderer",
                "thumbnail", "thumbnails"));
        it.explicit = hasExplicitBadge(r);
        it.live = hasLiveBadge(r);
        Object watch = Json.path(r, "navigationEndpoint", "watchEndpoint");
        it.id = Json.str(watch, "videoId");
        Object browse = Json.path(r, "navigationEndpoint", "browseEndpoint");
        if (browse != null) {
            it.browseId = Json.str(browse, "browseId");
            String pageType = Json.str(Json.path(browse,
                    "browseEndpointContextSupportedConfigs",
                    "browseEndpointContextMusicConfig", "pageType"));
            it.type = typeFromPageType(pageType, it.browseId);
        }
        finishItem(it);
        return valid(it) ? it : null;
    }

    private Item fromMultiRow(Object r) {
        Item it = new Item();
        it.title = Json.runsText(Json.get(r, "title"));
        it.subtitle = Json.runsText(Json.get(r, "subtitle"));
        String second = Json.runsText(Json.get(r, "secondSubtitle"));
        if (!second.isEmpty()) it.subtitle = it.subtitle.isEmpty() ? second
                : it.subtitle + " • " + second;
        it.duration = extractDuration(it.subtitle);
        it.thumb = bestThumb(Json.path(r, "thumbnail", "musicThumbnailRenderer",
                "thumbnail", "thumbnails"));
        it.explicit = hasExplicitBadge(r);
        Object watch = Json.findFirst(r, "watchEndpoint");
        it.id = Json.str(watch, "videoId");
        Object browse = Json.findFirst(r, "browseEndpoint");
        if (browse != null) {
            it.browseId = Json.str(browse, "browseId");
            String pageType = Json.str(Json.path(browse,
                    "browseEndpointContextSupportedConfigs",
                    "browseEndpointContextMusicConfig", "pageType"));
            it.type = typeFromPageType(pageType, it.browseId);
        }
        if (it.id != null && it.type == null) it.type = "episode";
        finishItem(it);
        if ("song".equals(it.type) && it.subtitle.toLowerCase().contains("episodio"))
            it.type = "episode";
        return valid(it) ? it : null;
    }

    private void finishItem(Item it) {
        String sub = it.subtitle == null ? "" : it.subtitle;
        if (it.id != null && (it.type == null || "song".equals(it.type))) {
            if (sub.startsWith("Video") || sub.startsWith("Vídeo") || sub.contains("• Video") || sub.contains("• Vídeo")) it.type = "video";
            else if (sub.startsWith("Episodio") || sub.contains("Podcast")) it.type = "episode";
            else it.type = "song";
        }
        if (it.type == null) it.type = it.id != null ? "song" : null;
        if (it.playable()) it.browseId = null;
        it.thumb = upgradeThumb(it.thumb);
    }

    private static boolean valid(Item it) {
        if (it.title.isEmpty() || it.type == null) return false;
        if (it.playable()) return true;
        return it.browseId != null;
    }

    private static boolean hasExplicitBadge(Object r) {
        List<Object> badges = new ArrayList<>();
        Json.findAll(r, "musicInlineBadgeRenderer", badges);
        for (Object b : badges) {
            String icon = Json.str(Json.path(b, "icon", "iconType"));
            if (icon != null && icon.contains("EXPLICIT")) return true;
        }
        return false;
    }

    private static boolean hasLiveBadge(Object r) {
        if (Json.findFirst(r, "liveBadgeRenderer") != null) return true;
        List<Object> badges = new ArrayList<>();
        Json.findAll(r, "musicInlineBadgeRenderer", badges);
        for (Object b : badges) {
            String icon = Json.str(Json.path(b, "icon", "iconType"));
            if (icon != null && icon.contains("LIVE")) return true;
        }
        String sub = Json.runsText(Json.findFirst(r, "subtitle"));
        return sub.contains("EN VIVO") || sub.contains("LIVE");
    }

    private static String typeFromPageType(String pageType, String browseId) {
        if (pageType != null) {
            if (pageType.contains("ALBUM")) return "album";
            if (pageType.contains("ARTIST") || pageType.contains("USER_CHANNEL")) return "artist";
            if (pageType.contains("PODCAST")) return "podcast";
            if (pageType.contains("PLAYLIST")) return "playlist";
        }
        if (browseId != null) {
            if (browseId.startsWith("MPREb")) return "album";
            if (browseId.startsWith("MPSPP")) return "podcast";
            if (browseId.startsWith("UC")) return "artist";
            if (browseId.startsWith("VL") || browseId.startsWith("PL")) return "playlist";
        }
        return null;
    }

    private static final Pattern DURATION = Pattern.compile("(\\d{1,2}:\\d{2}(?::\\d{2})?)");
    static String extractDuration(String text) {
        if (text == null) return "";
        Matcher m = DURATION.matcher(text);
        return m.find() ? m.group(1) : "";
    }

    private static String bestThumb(Object thumbnails) {
        List<Object> arr = Json.arr(thumbnails);
        if (arr == null || arr.isEmpty()) return "";
        String url = Json.str(arr.get(arr.size() - 1), "url");
        return url == null ? "" : url;
    }

    /** Pide la portada en mejor tamaño cuando la URL lo permite. */
    static String upgradeThumb(String url) {
        if (url == null || url.isEmpty()) return "";
        return url.replaceAll("=w\\d+-h\\d+", "=w544-h544")
                  .replaceAll("=s\\d+", "=s544");
    }
}
