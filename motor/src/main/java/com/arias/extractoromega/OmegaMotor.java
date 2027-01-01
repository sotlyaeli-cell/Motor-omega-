package com.arias.extractoromega;

import java.io.File;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * MOTOR OMEGA UNICO (2026-12-31, orden de Arias: "Junta todo lo que
 * tienes en un solo motor").
 *
 * Una sola API sobre las piezas que ya existian repartidas:
 * busqueda/radio/inicio, biblioteca y cola (OmegaExtractor +
 * OmegaLibrary + OmegaQueue), descargas por RAMAS que devuelven o se
 * destruyen, HLS propio, CLASSIC, WEB_REMIX con Cazador como respaldo
 * final, cortacircuitos por mecanismo/rama y puerta para torre/buzon.
 *
 * No duplica implementaciones: delega en las piezas probadas y pone
 * costuras inyectables para lo que vive en la app (HLS paralelo x2 de
 * Alfa, ejecutor WebView del Cazador, transporte del buzon). Sin esas
 * costuras conectadas, la rama correspondiente queda dormida y se
 * dice en el diagnostico; nunca se finge.
 *
 * Lineas de Arias que este motor respeta por construccion:
 * - No saltar el anti-bot: una rama anti-bot se enfria y se destruye
 *   en ese intento; no se rota identidad ni se cambia el agente como
 *   reaccion a un bloqueo.
 * - Resolver no es sobrevivir: una rama solo gana peso si completa
 *   pasando de 1 MB (o completa integra si la cancion pesa menos);
 *   HLS solo cuenta entero, con todos sus segmentos.
 * - Pesos aprendidos en el dispositivo, nunca heredados de otro
 *   entorno: el mapa de la torre sugiere, la memoria local decide.
 * - WEB_REMIX es respaldo final y no entra a Redivider hasta que
 *   Alfa complete una cancion con esa ruta en el HONOR.
 */
public final class OmegaMotor {

    public static final long ONE_MB = 1_000_000L;

    /** Ramas del cazador de caminos, en orden de politica. */
    public enum Branch {
        /** HLS con manifiesto IOS_PRODUCER: principal (5,3x medido). */
        HLS_IOS_PRODUCER,
        /** Enlace directo IOS_PRODUCER: segunda pierna principal. */
        CLASSIC_IOS_PRODUCER,
        /** Enlace directo VISIONOS: sube solo por memoria local. */
        CLASSIC_VISIONOS,
        /** HLS con manifiesto VISIONOS: ultimo recurso (1,0x). */
        HLS_VISIONOS,
        /** WEB_REMIX firma+n del Cazador: respaldo final. */
        WEB_REMIX_CAZADOR
    }

    /** Causa nombrada de muerte de una rama (disciplina del cazador). */
    public enum Failure {
        NONE, ANTI_BOT, HTTP_403, HTTP_429, NETWORK, INCOMPLETE,
        DID_NOT_PASS_1MB, UNAVAILABLE, FORMAT, INTERNAL
    }

    /** Receta del Cazador: reproductor + movimientos + n verificado. */
    public static final class Recipe {
        public String player = "";
        public String signatureOps = "";
        public boolean nVerified;
        public boolean rehunted;
        public Recipe() { }
        public Recipe(String player, String signatureOps,
                      boolean nVerified, boolean rehunted) {
            this.player = player == null ? "" : player;
            this.signatureOps = signatureOps == null ? "" : signatureOps;
            this.nVerified = nVerified;
            this.rehunted = rehunted;
        }
        public boolean usable() {
            return !player.isEmpty() && !signatureOps.isEmpty() && nVerified;
        }
    }

    /**
     * Puerta del Cazador en la app: resuelve WEB_REMIX con la receta
     * vigente (el ejecutor JS vive en la app, p. ej. WebView aislada
     * de Alfa). Sin puerta conectada, la rama WEB_REMIX duerme.
     */
    public interface HunterDoor {
        OmegaExtractor.Audio resolveWebRemix(String videoId,
                OmegaExtractor.Diag diag) throws Exception;
        Recipe currentRecipe();
    }

    /**
     * Descargador HLS inyectable: por defecto el base del motor
     * (OmegaHls secuencial); Alfa enchufa su capa paralela x2 sin que
     * el motor duplique ese codigo.
     */
    public interface HlsDownloader {
        Outcome download(String masterUrl, String origin, boolean saver,
                File dest, OmegaDownloader.Progress progress,
                OmegaDownloader.CancelToken token, String userAgent)
                throws Exception;
    }

    /**
     * Puerta torre/buzon: recibe receta/mapa y reporta resultados.
     * Sin servidor obligatorio: puede ser el buzon GitHub, Render o
     * nada. Solo datos de lista cerrada; nunca ordenes ni scripts.
     */
    public interface TowerDoor {
        /** JSON del mapa {version, recipe{...}, branchHints{...}} o null. */
        String fetchMapJson() throws Exception;
        /** Recibe el reporte redactado del motor. */
        void report(String redactedJson) throws Exception;
    }

    /** Resultado de recorrer una rama. */
    public static final class Outcome {
        public Branch branch;
        public boolean complete;
        public boolean cancelled;
        public long bytes;
        public long expectedBytes;
        public int segmentsDone = -1;
        public int segments = -1;
        public long latencyMs;
        public Failure failure = Failure.NONE;
        public String detail = "";
        /** Clave de colision: ramas con la misma clave convergen. */
        public String collisionKey = "";
        public File file;

        public boolean passed1Mb() { return bytes > ONE_MB; }

        /** Sobrevive solo si completa integra pasando de 1 MB. */
        public boolean survived() {
            if (!complete || cancelled) return false;
            if (segments > 0 && segmentsDone != segments) return false;
            if (expectedBytes > 0
                    && !OmegaRouter.validateIntegrity(bytes, expectedBytes))
                return false;
            return passed1Mb() || (expectedBytes > 0
                    && expectedBytes <= ONE_MB && bytes >= expectedBytes);
        }
    }

    /** Ejecutor de una rama; inyectable para pruebas sin red. */
    public interface BranchExecutor {
        Outcome run(Branch branch, String videoId,
                OmegaExtractor.Quality quality, File dest,
                OmegaDownloader.Progress progress,
                OmegaDownloader.CancelToken token,
                OmegaExtractor.Diag diag) throws Exception;
    }

    static final class BranchHealth {
        double weight;
        int ok;
        int fail;
        int consecutiveFails;
        long cooldownUntil;
        String lastDetail = "";
        BranchHealth(double w) { weight = w; }
    }

    private final OmegaExtractor extractor;
    private final OmegaLibrary library;
    private final OmegaQueue queue;
    private final EnumMap<Branch, BranchHealth> health =
            new EnumMap<>(Branch.class);
    private volatile HunterDoor hunter;
    private volatile TowerDoor tower;
    private volatile HlsDownloader hlsDownloader;
    private volatile BranchExecutor executorOverride;
    private volatile Recipe recipe = new Recipe();
    private volatile long towerMapVersion;
    private volatile OmegaExtractor.StateStore motorStore;
    private final List<String> lastPathTable = new ArrayList<>();

    public OmegaMotor() { this(new OmegaExtractor(), new OmegaLibrary()); }

    public OmegaMotor(OmegaExtractor extractor, OmegaLibrary library) {
        this.extractor = extractor;
        this.library = library;
        this.queue = new OmegaQueue();
        // Principales solo las probadas completando (Arias
        // 2026-12-31): HLS/IOS_PRODUCER y CLASSIC/IOS_PRODUCER.
        health.put(Branch.HLS_IOS_PRODUCER, new BranchHealth(0.50));
        health.put(Branch.CLASSIC_IOS_PRODUCER, new BranchHealth(0.35));
        health.put(Branch.CLASSIC_VISIONOS, new BranchHealth(0.08));
        health.put(Branch.HLS_VISIONOS, new BranchHealth(0.04));
        health.put(Branch.WEB_REMIX_CAZADOR, new BranchHealth(0.03));
    }

    // ---------- costuras de la app ----------

    public OmegaExtractor extractor() { return extractor; }
    public OmegaLibrary library() { return library; }
    public OmegaQueue queue() { return queue; }
    public void setHunterDoor(HunterDoor h) { hunter = h; }
    public void setTowerDoor(TowerDoor t) { tower = t; }
    public void setHlsDownloader(HlsDownloader h) { hlsDownloader = h; }
    /** Solo pruebas: sustituye el recorrido real de ramas. */
    public void setBranchExecutorForTest(BranchExecutor e) {
        executorOverride = e;
    }
    public Recipe recipe() { return recipe; }
    public long towerMapVersion() { return towerMapVersion; }

    /** Persistencia propia del motor (ramas/receta/version de mapa). */
    public void setMotorStateStore(OmegaExtractor.StateStore s) {
        motorStore = s;
        if (s != null) {
            try {
                String saved = s.load();
                if (saved != null && !saved.isEmpty()) restoreState(saved);
            } catch (Exception ignored) { }
        }
    }

    // ---------- busqueda / radio / inicio / ficha ----------

    /**
     * Normaliza el filtro que pide la cara de la app al vocabulario
     * del extractor. Bug Sonavia 0.1 (2026-12-31): la cara mandaba
     * "" para Todo y plurales (songs/albums/artists); pageFrom
     * descartaba todo item cuyo tipo no igualara ese texto y la
     * busqueda volvia vacia siempre. null = Todo mezclado.
     */
    public static String normalizeSearchFilter(String filter) {
        if (filter == null) return null;
        switch (filter.trim().toLowerCase()) {
            case "": case "all": case "todo": return null;
            case "songs": case "canciones": return "song";
            case "albums": case "albumes": case "álbumes": return "album";
            case "artists": case "artistas": return "artist";
            case "playlists": return "playlist";
            case "videos": return "video";
            case "podcasts": return "podcast";
            case "episodes": return "episode";
            default: return filter.trim().toLowerCase();
        }
    }

    public OmegaExtractor.Page search(String q, String filter) throws Exception {
        String f = normalizeSearchFilter(filter);
        OmegaExtractor.Page p = f == null
                ? extractor.searchAll(q)
                : extractor.searchPage(q, f);
        library.recordSearch(q);
        return p;
    }
    public List<String> suggestions(String input) throws Exception {
        return extractor.suggestions(input);
    }
    public OmegaExtractor.Page home() throws Exception { return extractor.home(); }
    public OmegaExtractor.Page explore() throws Exception {
        return extractor.explore();
    }
    public List<OmegaExtractor.Item> radio(String videoId) throws Exception {
        return extractor.radio(videoId);
    }
    public List<OmegaExtractor.Item> radioLong(String videoId, int target)
            throws Exception {
        return extractor.radioLong(videoId, target);
    }
    public OmegaExtractor.Lyrics lyrics(String videoId) throws Exception {
        return extractor.lyrics(videoId);
    }
    public OmegaExtractor.SongInfo songInfo(String videoId) throws Exception {
        return extractor.songInfo(videoId);
    }
    public OmegaExtractor.Audio resolve(String videoId,
            OmegaExtractor.Quality quality, OmegaExtractor.Diag diag)
            throws Exception {
        return extractor.resolveAudio(videoId, quality, diag, false);
    }
    public boolean refreshWebContext(boolean force) {
        return extractor.refreshWebContext(force);
    }

    // ---------- orden de ramas: politica + aprendizaje local ----------

    /**
     * Orden de intento. La politica manda en los extremos (HLS de
     * IOS_PRODUCER abre salvo enfriada o muy degradada; WEB_REMIX
     * siempre cierra), el aprendizaje local ordena el centro.
     */
    public synchronized List<Branch> branchOrder() {
        long now = System.currentTimeMillis();
        List<Branch> alive = new ArrayList<>();
        for (Branch b : Branch.values())
            if (health.get(b).cooldownUntil <= now) alive.add(b);
        alive.sort((a, b) -> {
            int ta = tier(a), tb = tier(b);
            if (ta != tb) return Integer.compare(ta, tb);
            return Double.compare(health.get(b).weight,
                    health.get(a).weight);
        });
        return alive;
    }

    private int tier(Branch b) {
        switch (b) {
            case HLS_IOS_PRODUCER:
                // Principal, salvo degradada de verdad.
                return health.get(b).weight
                        >= health.get(Branch.CLASSIC_IOS_PRODUCER).weight
                                * 0.5 ? 0 : 1;
            case CLASSIC_IOS_PRODUCER: return 1;
            case CLASSIC_VISIONOS:
                // Solo entra al grupo principal si la memoria local
                // del dispositivo la respalda con peso aprendido.
                return health.get(b).weight >= 0.20 ? 1 : 2;
            case HLS_VISIONOS: return 3; // ultimo recurso, 1,0x
            default: return 4; // WEB_REMIX_CAZADOR respaldo final
        }
    }

    public synchronized double branchWeight(Branch b) {
        return health.get(b).weight;
    }
    public synchronized boolean branchCooled(Branch b) {
        return health.get(b).cooldownUntil > System.currentTimeMillis();
    }

    synchronized void recordOutcome(Outcome o) {
        BranchHealth h = health.get(o.branch);
        if (o.survived()) {
            h.ok++;
            h.consecutiveFails = 0;
            h.cooldownUntil = 0;
            h.weight = clamp(h.weight + 0.03);
            h.lastDetail = "completa " + o.bytes + " bytes";
        } else if (!o.cancelled) {
            h.fail++;
            h.consecutiveFails++;
            h.weight = clamp(h.weight * 0.72);
            h.lastDetail = o.failure + ": " + o.detail;
            if (o.failure == Failure.ANTI_BOT
                    || o.failure == Failure.HTTP_429) {
                // Se enfria SOLA esta rama; no abre circuito global
                // ni se rota identidad. El otro mecanismo sigue.
                h.cooldownUntil = System.currentTimeMillis()
                        + (o.failure == Failure.HTTP_429
                                ? 5 * 60_000L : 30 * 60_000L);
            } else if (h.consecutiveFails >= 3) {
                h.cooldownUntil = System.currentTimeMillis() + 5 * 60_000L;
            }
        }
        normalizeWeights();
        persist();
    }

    private static double clamp(double w) {
        return Math.max(0.02, Math.min(0.90, w));
    }

    private void normalizeWeights() {
        double sum = 0;
        for (BranchHealth h : health.values()) sum += h.weight;
        if (sum <= 0) return;
        for (BranchHealth h : health.values()) h.weight = clamp(h.weight / sum);
    }

    // ---------- descarga por ramas ----------

    /**
     * Abre portales en orden: cada rama se recorre; si devuelve la
     * cancion completa, las demas se cierran; si muere, se destruye
     * con causa anotada y se sigue con la siguiente. Colision: si una
     * rama muere con la misma clave que otra ya muerta en este
     * intento, las ramas restantes con esa clave no se abren.
     * HTTP 429 detiene todo: no se prueba en bucle.
     */
    public Outcome download(String videoId, OmegaExtractor.Quality quality,
            File dest, OmegaDownloader.Progress progress,
            OmegaDownloader.CancelToken token, OmegaExtractor.Diag diag)
            throws Exception {
        synchronized (lastPathTable) { lastPathTable.clear(); }
        Set<String> collided = new HashSet<>();
        Outcome last = null;
        for (Branch branch : branchOrder()) {
            if (token != null && token.cancelled()) {
                Outcome o = new Outcome();
                o.branch = branch; o.cancelled = true; o.file = partOf(dest);
                o.bytes = o.file.exists() ? o.file.length() : 0;
                return o;
            }
            String key = collisionKeyOf(branch);
            if (collided.contains(key)) {
                notePath(branch, "no abierta: colision con rama ya "
                        + "destruida (" + key + ")");
                continue;
            }
            long t0 = System.currentTimeMillis();
            Outcome o;
            try {
                o = executor().run(branch, videoId, quality, dest,
                        progress, token, diag);
                if (o == null) o = dead(branch, Failure.INTERNAL,
                        "ejecutor sin resultado");
            } catch (Exception e) {
                o = dead(branch, classify(e), String.valueOf(e.getMessage()));
            }
            o.branch = branch;
            if (o.latencyMs <= 0) o.latencyMs = System.currentTimeMillis() - t0;
            if (o.file == null) o.file = dest;
            if (o.cancelled) return o;
            if (!o.survived() && o.failure == Failure.NONE)
                o.failure = !o.passed1Mb() && o.complete
                        ? Failure.DID_NOT_PASS_1MB : Failure.INCOMPLETE;
            recordOutcome(o);
            // Reflejar en el router por mecanismo que ya usa Redivider.
            OmegaRouter.Mechanism mech = branch
                            == Branch.CLASSIC_IOS_PRODUCER
                    || branch == Branch.CLASSIC_VISIONOS
                    || branch == Branch.WEB_REMIX_CAZADOR
                    ? OmegaRouter.Mechanism.CLASSIC
                    : OmegaRouter.Mechanism.HLS;
            if (o.survived())
                extractor.router().recordSuccess(mech, o.latencyMs, true,
                        "rama " + branch + " completa");
            else if (o.failure == Failure.ANTI_BOT
                    || o.failure == Failure.HTTP_429)
                extractor.router().recordBotBlocked(mech,
                        o.failure == Failure.HTTP_429 ? 5 * 60_000L
                                : 30 * 60_000L,
                        "rama " + branch + " " + o.failure);
            else
                extractor.router().recordFailure(mech, o.latencyMs,
                        "rama " + branch + " " + o.failure);
            notePath(branch, o.survived()
                    ? "DEVUELVE " + o.bytes + " bytes en "
                            + o.latencyMs + " ms"
                    : "DESTRUIDA " + o.failure + " (" + o.bytes
                            + " bytes) " + o.detail);
            if (diag != null) diag.log("Rama " + branch + ": "
                    + (o.survived() ? "devuelve" : "destruida "
                            + o.failure));
            last = o;
            if (o.survived()) return o;
            if (o.failure == Failure.HTTP_429) return o; // parar, no bucle
            if (!o.collisionKey.isEmpty()) collided.add(o.collisionKey);
            else collided.add(key);
            deletePartials(dest);
        }
        if (last == null) {
            last = dead(Branch.HLS_IOS_PRODUCER, Failure.UNAVAILABLE,
                    "todas las ramas enfriadas; se avisa, no se fuerza");
            notePath(last.branch, "DESTRUIDA " + last.failure);
        }
        return last;
    }

    private static String collisionKeyOf(Branch b) {
        // HLS comparte mecanismo: si el manifiesto de IOS_PRODUCER
        // muere por anti-bot, el de VISIONOS es otra vereda (otro
        // origen) y no colisiona; colisiona solo consigo mismo.
        return b.name();
    }

    private BranchExecutor executor() {
        BranchExecutor e = executorOverride;
        return e != null ? e : this::runBranch;
    }

    /** Recorrido real de cada rama con las piezas probadas. */
    private Outcome runBranch(Branch branch, String videoId,
            OmegaExtractor.Quality quality, File dest,
            OmegaDownloader.Progress progress,
            OmegaDownloader.CancelToken token, OmegaExtractor.Diag diag)
            throws Exception {
        boolean saver = quality == OmegaExtractor.Quality.SAVER;
        switch (branch) {
            case HLS_IOS_PRODUCER: {
                String manifest = extractor.resolveHlsManifest(videoId, diag);
                if (manifest == null) return dead(branch,
                        Failure.UNAVAILABLE,
                        "IOS_PRODUCER no entrego manifiesto HLS");
                return downloadHls(branch, manifest, "IOS_PRODUCER",
                        saver, dest, progress, token, "");
            }
            case CLASSIC_IOS_PRODUCER:
            case CLASSIC_VISIONOS: {
                String wanted = branch == Branch.CLASSIC_IOS_PRODUCER
                        ? "IOS_PRODUCER" : "VISIONOS";
                OmegaExtractor.Audio a = resolveOnly(wanted, videoId,
                        quality, diag);
                if (a.url == null || a.limitedBeyond1Mb)
                    return dead(branch, Failure.DID_NOT_PASS_1MB,
                            "solo rutas limitadas a 1 MB ("
                            + a.client + ")");
                OmegaDownloader.Result r = OmegaDownloader.download(
                        a.url, dest, 0, progress, a.userAgent, token);
                Outcome o = fromResult(branch, r);
                o.expectedBytes = a.contentLength;
                o.detail = a.client + " itag " + a.itag;
                return o;
            }
            case HLS_VISIONOS: {
                OmegaExtractor.Audio a = resolveOnly("VISIONOS", videoId,
                        quality, diag);
                if (a.hlsManifestUrl == null || a.hlsManifestUrl.isEmpty()
                        || !"VISIONOS".equals(a.client))
                    return dead(branch, Failure.UNAVAILABLE,
                            "VISIONOS no entrego manifiesto HLS");
                return downloadHls(branch, a.hlsManifestUrl, "VISIONOS",
                        saver, dest, progress, token, a.userAgent);
            }
            default: { // WEB_REMIX_CAZADOR, respaldo final
                HunterDoor h = hunter;
                if (h == null) return dead(branch, Failure.UNAVAILABLE,
                        "Cazador dormido: la app no conecto su puerta");
                Recipe r = h.currentRecipe();
                if (r != null) recipe = r;
                OmegaExtractor.Audio a = h.resolveWebRemix(videoId, diag);
                if (a == null || a.url == null) return dead(branch,
                        Failure.UNAVAILABLE,
                        "WEB_REMIX no entrego enlace firmado");
                OmegaDownloader.Result res = OmegaDownloader.download(
                        a.url, dest, 0, progress, a.userAgent, token);
                Outcome o = fromResult(branch, res);
                o.expectedBytes = a.contentLength;
                o.detail = "WEB_REMIX itag " + a.itag
                        + " reproductor " + recipe.player;
                return o;
            }
        }
    }


    private static final String[] KNOWN_CLIENTS = {
        "VISIONOS", "ANDROID", "IOS", "IOS_PRODUCER", "ANDROID_VR",
        "ANDROID_MUSIC", "TVHTML5_SIMPLY_EMBEDDED_PLAYER", "MWEB",
        "IOS_MUSIC", "ANDROID_TESTSUITE", "ANDROID_CREATOR",
        "TVHTML5", "WEB_REMIX", "WEB"
    };

    /**
     * Resuelve SOLO con el cliente de la rama: ANDROID/IOS (cortan
     * al mega) y las anti-bot/UNPLAYABLE nunca se cuelan en una
     * rama principal ni quedan como principales.
     */
    private OmegaExtractor.Audio resolveOnly(String wanted, String videoId,
            OmegaExtractor.Quality quality, OmegaExtractor.Diag diag)
            throws Exception {
        Set<String> excluded = new HashSet<>();
        for (String c : KNOWN_CLIENTS)
            if (!c.equals(wanted)) excluded.add(c);
        return extractor.resolveAudio(videoId, quality, diag, false,
                excluded);
    }

    private Outcome downloadHls(Branch branch, String manifest,
            String origin, boolean saver, File dest,
            OmegaDownloader.Progress progress,
            OmegaDownloader.CancelToken token, String userAgent)
            throws Exception {
        HlsDownloader h = hlsDownloader;
        if (h != null) {
            Outcome o = h.download(manifest, origin, saver, dest,
                    progress, token, userAgent);
            if (o != null) { o.branch = branch; return o; }
        }
        OmegaHls.Result hr = new OmegaHls().download(manifest, dest,
                saver, progress, token, userAgent);
        Outcome o = new Outcome();
        o.branch = branch;
        o.file = hr.file; o.bytes = hr.bytes; o.complete = hr.complete;
        o.cancelled = hr.cancelled;
        o.segmentsDone = hr.segmentsDone; o.segments = hr.segments;
        o.detail = "HLS " + origin + " itag " + hr.itag + " "
                + hr.segmentsDone + "/" + hr.segments + " segmentos";
        if (!hr.integrityOk && hr.complete) o.failure = Failure.INCOMPLETE;
        return o;
    }

    private static Outcome fromResult(Branch branch,
            OmegaDownloader.Result r) {
        Outcome o = new Outcome();
        o.branch = branch;
        o.file = r.file; o.bytes = r.bytes; o.complete = r.complete;
        o.cancelled = r.cancelled;
        return o;
    }

    private static Outcome dead(Branch branch, Failure f, String detail) {
        Outcome o = new Outcome();
        o.branch = branch; o.failure = f; o.detail = detail;
        return o;
    }

    static Failure classify(Throwable e) {
        String m = String.valueOf(e.getMessage()).toLowerCase(Locale.US);
        if (m.contains("429")) return Failure.HTTP_429;
        if (m.contains("403")) return Failure.HTTP_403;
        if (m.contains("bot") || m.contains("login_required")
                || m.contains("inicia sesión")
                || m.contains("inicia sesion")) return Failure.ANTI_BOT;
        if (OmegaExtractor.isNetworkError(e)) return Failure.NETWORK;
        return Failure.INTERNAL;
    }

    private static File partOf(File dest) {
        return new File(dest.getParentFile(), dest.getName() + ".part");
    }

    private static void deletePartials(File dest) {
        File part = partOf(dest);
        if (part.exists()) part.delete();
        File meta = new File(part.getPath() + ".meta");
        if (meta.exists()) meta.delete();
        File hmeta = new File(part.getPath() + ".hlsmeta");
        if (hmeta.exists()) hmeta.delete();
    }

    private void notePath(Branch b, String line) {
        synchronized (lastPathTable) {
            lastPathTable.add(b + " -> " + line);
        }
    }

    /** Tabla de caminos del ultimo intento, para diagnostico. */
    public List<String> lastPathTable() {
        synchronized (lastPathTable) {
            return new ArrayList<>(lastPathTable);
        }
    }

    /** Descarga una coleccion cancion por cancion por las ramas. */
    public OmegaDownloader.CollectionResult downloadCollection(
            List<OmegaExtractor.Item> items, File dir,
            OmegaExtractor.Quality quality,
            OmegaDownloader.CollectionProgress progress,
            OmegaDownloader.CancelToken token,
            OmegaExtractor.Diag diag) {
        OmegaDownloader.CollectionResult result =
                new OmegaDownloader.CollectionResult();
        if (items == null) return result;
        if (dir != null) dir.mkdirs();
        for (int i = 0; i < items.size(); i++) {
            if (token != null && token.cancelled()) {
                result.cancelled = true; break;
            }
            OmegaExtractor.Item item = items.get(i);
            if (item == null || !item.playable()) {
                result.failed++;
                result.errors.add("Elemento " + (i + 1)
                        + ": no es reproducible");
                continue;
            }
            File dest = new File(dir,
                    OmegaDownloader.fileNameFor(item, "audio/mp4"));
            if (dest.exists() && dest.length() > 0) {
                result.ok++; result.files.add(dest); continue;
            }
            try {
                final int index = i;
                Outcome o = download(item.id, quality, dest,
                        (done, total) -> {
                            if (progress != null) progress.onItem(index,
                                    items.size(), item, done, total);
                        }, token, diag);
                if (o.cancelled) { result.cancelled = true; break; }
                if (o.survived()) {
                    OmegaDownloader.saveMetadata(dest, item,
                            "audio/mp4", 0);
                    result.ok++; result.files.add(dest);
                } else {
                    result.failed++;
                    result.errors.add(item.title + ": " + o.failure
                            + " " + o.detail);
                }
            } catch (Exception e) {
                result.failed++;
                result.errors.add(item.title + ": " + e.getMessage());
            }
        }
        return result;
    }

    // ---------- cazador: receta y cambio de reproductor ----------

    /**
     * Registra el reproductor visto. Devuelve true si cambio contra
     * la receta vigente: hay que re-cazar antes de confiar en
     * WEB_REMIX. No caza aqui: cazar es del Cazador en la app/torre.
     */
    public synchronized boolean notePlayerSeen(String playerVersion) {
        if (playerVersion == null || playerVersion.isEmpty()) return false;
        if (recipe.player.isEmpty()) {
            recipe.player = playerVersion;
            persist();
            return false;
        }
        boolean changed = !recipe.player.equals(playerVersion);
        if (changed) {
            recipe = new Recipe(playerVersion, "", false, false);
            persist();
        }
        return changed;
    }

    public synchronized void setRecipe(Recipe r) {
        if (r != null) { recipe = r; persist(); }
    }

    // ---------- torre / buzon ----------

    /**
     * Aplica el mapa de la torre: version monotona, receta y pistas
     * de rama acotadas. Rechaza cualquier cosa que parezca orden o
     * script: la torre sugiere mapa, nunca manda ejecutar.
     * Devuelve "" si aplico, o la causa del rechazo.
     */
    public synchronized String applyTowerMap(String json) {
        if (json == null || json.isEmpty()) return "mapa vacio";
        String low = json.toLowerCase(Locale.US);
        if (low.contains("\"script\"") || low.contains("\"command\"")
                || low.contains("\"orden\"") || low.contains("eval("))
            return "rechazado: el mapa trae ordenes/scripts, no mapa";
        Object root;
        try { root = Json.parse(json); }
        catch (Exception e) { return "mapa no es JSON valido"; }
        Map<String, Object> m = Json.obj(root);
        if (m == null) return "mapa no es objeto";
        long version = asLong(m.get("version"));
        if (version <= towerMapVersion)
            return "mapa viejo o repetido (version " + version + ")";
        Map<String, Object> r = Json.obj(m.get("recipe"));
        if (r != null) {
            Recipe nr = new Recipe(Json.str(r, "player"),
                    Json.str(r, "signatureOps"),
                    Boolean.TRUE.equals(r.get("nVerified")),
                    Boolean.TRUE.equals(r.get("rehunted")));
            if (!nr.player.isEmpty()) recipe = nr;
        }
        Map<String, Object> hints = Json.obj(m.get("branchHints"));
        if (hints != null) {
            // Pista acotada: mueve el peso como mucho +-0.05. La
            // memoria local sigue mandando sobre la sugerencia.
            for (Branch b : Branch.values()) {
                Object v = hints.get(b.name());
                if (v == null && b == Branch.CLASSIC_IOS_PRODUCER)
                    v = hints.get("CLASSIC"); // mapa anterior
                if (v instanceof Number) {
                    double hint = ((Number) v).doubleValue();
                    BranchHealth h = health.get(b);
                    double delta = Math.max(-0.05, Math.min(0.05,
                            hint - h.weight));
                    h.weight = clamp(h.weight + delta);
                }
            }
            normalizeWeights();
        }
        towerMapVersion = version;
        persist();
        return "";
    }

    /** Pide el mapa a la torre si hay puerta; "" si aplico o no hay. */
    public String syncTower() {
        TowerDoor t = tower;
        if (t == null) return "sin torre conectada (opcional)";
        try { return applyTowerMap(t.fetchMapJson()); }
        catch (Exception e) { return "torre no respondio: "
                + e.getMessage(); }
    }

    /** Reporta a la torre el diagnostico redactado, si hay puerta. */
    public String reportToTower() {
        TowerDoor t = tower;
        if (t == null) return "sin torre conectada (opcional)";
        try { t.report(diagnosticsJson()); return ""; }
        catch (Exception e) { return "reporte fallo: " + e.getMessage(); }
    }

    private static long asLong(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : 0;
    }

    // ---------- diagnostico redactado ----------

    /** Quita URLs firmadas, visitorData y llaves de cualquier texto. */
    public static String redact(String text) {
        if (text == null) return "";
        String out = text.replaceAll("https?://\\S+", "[url]");
        out = out.replaceAll("(?i)(visitorData|visitor_data|token|"
                + "authorization|api[_-]?key|pot|sig|lsig|n)="
                + "[^\\s&\"']+", "$1=[redactado]");
        out = out.replaceAll("(?i)\"(visitorData|token|authorization)\""
                + "\\s*:\\s*\"[^\"]*\"", "\"$1\":\"[redactado]\"");
        return out;
    }

    public synchronized String diagnosticsText() {
        StringBuilder b = new StringBuilder();
        b.append("MOTOR OMEGA UNICO\n");
        b.append(extractor.diagnosticsText()).append("\n");
        b.append("Ramas (peso aprendido en el dispositivo):\n");
        for (Branch br : Branch.values()) {
            BranchHealth h = health.get(br);
            b.append(" · ").append(br)
             .append(" peso=").append(String.format(Locale.US, "%.2f",
                     h.weight))
             .append(" ok=").append(h.ok).append(" fail=").append(h.fail)
             .append(branchCooled(br) ? " ENFRIADA" : "")
             .append(h.lastDetail.isEmpty() ? ""
                     : " · " + h.lastDetail)
             .append("\n");
        }
        b.append("Cazador: reproductor ")
         .append(recipe.player.isEmpty() ? "sin receta" : recipe.player)
         .append(" · n ").append(recipe.nVerified ? "verificado"
                 : "sin verificar")
         .append(recipe.rehunted ? " · re-cazada" : "")
         .append(" · puerta ").append(hunter == null ? "dormida"
                 : "conectada").append("\n");
        b.append("Torre: ").append(tower == null ? "sin conectar"
                : "conectada, mapa v" + towerMapVersion).append("\n");
        List<String> paths = lastPathTable();
        if (!paths.isEmpty()) {
            b.append("Caminos del ultimo intento:\n");
            for (String p : paths) b.append("  ").append(p).append("\n");
        }
        return redact(b.toString());
    }

    public String diagnosticsJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("motor", "extractorOMEGA-unico");
        root.put("towerMapVersion", towerMapVersion);
        Map<String, Object> branches = new LinkedHashMap<>();
        synchronized (this) {
            for (Branch br : Branch.values()) {
                BranchHealth h = health.get(br);
                Map<String, Object> bh = new LinkedHashMap<>();
                bh.put("weight", Math.round(h.weight * 1000) / 1000.0);
                bh.put("ok", h.ok);
                bh.put("fail", h.fail);
                bh.put("cooled", branchCooled(br));
                branches.put(br.name(), bh);
            }
        }
        root.put("branches", branches);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("player", recipe.player);
        r.put("nVerified", recipe.nVerified);
        r.put("rehunted", recipe.rehunted);
        root.put("recipe", r);
        root.put("paths", lastPathTable());
        root.put("circuitOpen", extractor.circuitOpen());
        return redact(Json.stringify(root));
    }

    // ---------- estado propio ----------

    public synchronized String exportState() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("towerMapVersion", towerMapVersion);
        Map<String, Object> branches = new LinkedHashMap<>();
        for (Branch br : Branch.values()) {
            BranchHealth h = health.get(br);
            Map<String, Object> bh = new LinkedHashMap<>();
            bh.put("weight", h.weight);
            bh.put("ok", h.ok);
            bh.put("fail", h.fail);
            branches.put(br.name(), bh);
        }
        root.put("branches", branches);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("player", recipe.player);
        r.put("signatureOps", recipe.signatureOps);
        r.put("nVerified", recipe.nVerified);
        r.put("rehunted", recipe.rehunted);
        root.put("recipe", r);
        return Json.stringify(root);
    }

    /** Estado viejo/corrupto no rompe: se queda con lo que haya. */
    public synchronized void restoreState(String json) {
        try {
            Map<String, Object> m = Json.obj(Json.parse(json));
            if (m == null || !m.containsKey("branches")) return;
            towerMapVersion = asLong(m.get("towerMapVersion"));
            Map<String, Object> branches = Json.obj(m.get("branches"));
            if (branches != null) {
                for (Branch br : Branch.values()) {
                    Map<String, Object> bh = Json.obj(branches.get(br.name()));
                    if (bh == null && br == Branch.CLASSIC_IOS_PRODUCER)
                        bh = Json.obj(branches.get("CLASSIC"));
                    if (bh == null) continue;
                    BranchHealth h = health.get(br);
                    if (bh.get("weight") instanceof Number)
                        h.weight = clamp(((Number) bh.get("weight"))
                                .doubleValue());
                    h.ok = (int) asLong(bh.get("ok"));
                    h.fail = (int) asLong(bh.get("fail"));
                }
                normalizeWeights();
            }
            Map<String, Object> r = Json.obj(m.get("recipe"));
            if (r != null) recipe = new Recipe(Json.str(r, "player"),
                    Json.str(r, "signatureOps"),
                    Boolean.TRUE.equals(r.get("nVerified")),
                    Boolean.TRUE.equals(r.get("rehunted")));
        } catch (Exception ignored) { }
    }

    private void persist() {
        OmegaExtractor.StateStore s = motorStore;
        if (s != null) {
            try { s.save(exportState()); } catch (Exception ignored) { }
        }
    }
}
