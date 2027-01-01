package com.arias.alfamusic;

import com.arias.extractoromega.OmegaDownloader;
import com.arias.extractoromega.OmegaExtractor;
import com.arias.extractoromega.OmegaHls;
import com.arias.extractoromega.OmegaRouter;

import java.io.File;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * OMEGA ROUTER + HLS + cortacircuitos corregido (2026-12-29).
 * Offline con fixtures inventados, sin red ni URLs reales.
 */
public final class OmegaRouterHlsTest {
    static int pass, fail;
    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + " — " + detail);
        if (ok) pass++; else fail++;
    }

    static final String MASTER = HlsFixtures.MASTER_WITH_VIDEO;
    static final int SEGMENT_COUNT = 4;
    static final int SEGMENT_BYTES = 114_000; // ~131 kbps * 7 s
    static final double SEGMENT_DUR_SEC = 7.0;
    static final int CANCEL_AFTER_SEGMENTS = 2;
    // Rutas buenas: su anti-bot sí cuenta para el circuito global.
    static final Set<String> GOOD_ROUTES = Set.of(
            "VISIONOS", "IOS_PRODUCER", "ANDROID", "IOS");

    static String media(int segments, double dur) {
        return HlsFixtures.media(segments, dur);
    }

    public static void main(String[] args) throws Exception {
        // ---- Parser HLS ----
        List<OmegaHls.Rendition> rends = OmegaHls.parseMaster(MASTER,
                "https://example.invalid/master.m3u8");
        OmegaHls.Rendition quality = OmegaHls.chooseAudio(rends, false);
        OmegaHls.Rendition saver = OmegaHls.chooseAudio(rends, true);
        check("HLS parser maestro elige 234 calidad / 233 ahorro",
                rends.size() == 3 && quality != null && quality.itag == 234
                        && saver != null && saver.itag == 233,
                rends.toString());
        int longCount = 38;
        double longSegDur = 6.9;
        OmegaHls.MediaPlaylist mp = OmegaHls.parseMedia(
                media(longCount, longSegDur),
                "https://example.invalid/itag/234/playlist.m3u8");
        check("HLS parser media: 38 segmentos, duración y ENDLIST",
                mp.segments.size() == longCount && mp.ended && !mp.live()
                        && Math.abs(mp.totalDurationSec
                                - longCount * longSegDur) < 0.01
                        && mp.segments.get(0).uri.endsWith("/itag/234/seg0.ts"),
                mp.segments.size() + " seg, " + mp.totalDurationSec + " s");
        OmegaHls.MediaPlaylist liveMp = OmegaHls.parseMedia(
                HlsFixtures.media(3, SEGMENT_DUR_SEC, false),
                "https://example.invalid/itag/234/playlist.m3u8");
        check("HLS parser media en vivo sin ENDLIST",
                liveMp.live() && !liveMp.ended && liveMp.segments.size() == 3,
                "live=" + liveMp.live() + " seg=" + liveMp.segments.size());
        check("HLS sin audio puro no finge con muxada",
                OmegaHls.chooseAudio(OmegaHls.parseMaster(
                        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,"
                        + "CODECS=\"avc1\",RESOLUTION=640x360\nx.m3u8\n",
                        "https://example.invalid/m.m3u8"), false) == null,
                "null correcto");
        // Muxada de verdad (video+audio en una rendición, sin audio
        // puro): se parsea como muxada y chooseAudio no la finge.
        List<OmegaHls.Rendition> muxOnly = OmegaHls.parseMaster(
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,"
                + "CODECS=\"avc1.4d401f,mp4a.40.2\",RESOLUTION=640x360\n"
                + "https://example.invalid/itag/18/playlist.m3u8\n",
                "https://example.invalid/m.m3u8");
        check("HLS muxada con mp4a se reconoce y no se elige como audio",
                muxOnly.size() == 1 && !muxOnly.get(0).audioOnly
                        && muxOnly.get(0).codecs.contains("mp4a")
                        && OmegaHls.chooseAudio(muxOnly, false) == null
                        && OmegaHls.chooseAudio(muxOnly, true) == null,
                muxOnly.toString());

        // ---- Descarga HLS cosiendo + reanudación por segmento ----
        File dir = Files.createTempDirectory("omega-hls-test").toFile();
        AtomicInteger segCalls = new AtomicInteger();
        OmegaHls hls = new OmegaHls(
                (url, ua) -> url.contains("master") ? MASTER : media(SEGMENT_COUNT, SEGMENT_DUR_SEC),
                (url, ua) -> {
                    segCalls.incrementAndGet();
                    byte[] data = new byte[SEGMENT_BYTES];
                    java.util.Arrays.fill(data, (byte) 'a');
                    return data;
                });
        File dest = new File(dir, "cancion.m4a");
        OmegaDownloader.SimpleCancelToken cancel =
                new OmegaDownloader.SimpleCancelToken();
        OmegaHls.Result r1 = hls.download("https://example.invalid/master.m3u8",
                dest, false, (done, total) -> { if (done >= (long) CANCEL_AFTER_SEGMENTS * SEGMENT_BYTES) cancel.cancel(); },
                cancel, "ua-test");
        check("HLS cancelable entre segmentos deja .part reanudable",
                r1.cancelled && !r1.complete && r1.segmentsDone == CANCEL_AFTER_SEGMENTS
                        && segCalls.get() == CANCEL_AFTER_SEGMENTS,
                "hechos=" + r1.segmentsDone + "/" + r1.segments);
        OmegaHls.Result r2 = hls.download("https://example.invalid/master.m3u8",
                dest, false, null, null, "ua-test");
        check("HLS reanuda por segmento sin re-pedir los hechos",
                r2.complete && r2.integrityOk && r2.resumed
                        && r2.bytes == (long) SEGMENT_COUNT * SEGMENT_BYTES
                        && segCalls.get() == SEGMENT_COUNT
                        && dest.exists() && dest.length() == (long) SEGMENT_COUNT * SEGMENT_BYTES,
                "bytes=" + r2.bytes + " llamadasSeg=" + segCalls.get());
        // Segmento vacío = integridad, no se cose basura.
        OmegaHls hlsEmpty = new OmegaHls(
                (url, ua) -> url.contains("master") ? MASTER : media(2, SEGMENT_DUR_SEC),
                (url, ua) -> new byte[0]);
        boolean emptyThrew = false;
        try {
            hlsEmpty.download("https://example.invalid/master.m3u8",
                    new File(dir, "vacia.m4a"), false, null, null, "ua");
        } catch (Exception e) {
            emptyThrew = String.valueOf(e.getMessage()).contains("vacío");
        }
        check("HLS segmento vacío se rechaza por integridad", emptyThrew,
                "lanzó con mensaje de integridad");

        // ---- Router: pesos, latencia, inyección de fallos ----
        OmegaRouter router = new OmegaRouter(new Random(7));
        check("router pesos iniciales 60/40",
                Math.abs(router.effectiveWeight(OmegaRouter.Mechanism.CLASSIC) - 0.6) < 0.001
                        && Math.abs(router.effectiveWeight(OmegaRouter.Mechanism.HLS) - 0.4) < 0.001,
                router.diagnosticsText());
        // Latencia sostenida >3x mediana penaliza aunque íntegro.
        for (int i = 0; i < 4; i++)
            router.recordSuccess(OmegaRouter.Mechanism.CLASSIC, 1000, true, "ok");
        double beforeSlow = router.weight(OmegaRouter.Mechanism.CLASSIC);
        router.recordSuccess(OmegaRouter.Mechanism.CLASSIC, 130_000, true, "ok lento");
        check("router penaliza latencia >3x mediana (estrangulado)",
                router.weight(OmegaRouter.Mechanism.CLASSIC) < beforeSlow,
                beforeSlow + " -> " + router.weight(OmegaRouter.Mechanism.CLASSIC));
        // Integridad mala cuenta como fallo.
        double beforeTrunc = router.weight(OmegaRouter.Mechanism.HLS);
        router.recordSuccess(OmegaRouter.Mechanism.HLS, 500, false, "truncada");
        check("router integridad truncada pierde peso",
                router.weight(OmegaRouter.Mechanism.HLS) < beforeTrunc,
                beforeTrunc + " -> " + router.weight(OmegaRouter.Mechanism.HLS));
        // 3 fallos seguidos enfrían solo ese mecanismo.
        OmegaRouter r2r = new OmegaRouter(new Random(1));
        for (int i = 0; i < 3; i++)
            r2r.recordFailure(OmegaRouter.Mechanism.CLASSIC, 100, "fallo");
        // Enfriado = peso efectivo 0: pick nunca lo devuelve, no es
        // ruleta con exploración (verificado en OmegaRouter.pick).
        boolean picksHls = true;
        for (int i = 0; i < 100; i++)
            if (r2r.pick(true, true) != OmegaRouter.Mechanism.HLS) picksHls = false;
        check("router 3 fallos enfrían solo CLASSIC, HLS sigue",
                r2r.cooled(OmegaRouter.Mechanism.CLASSIC)
                        && !r2r.cooled(OmegaRouter.Mechanism.HLS) && picksHls
                        && r2r.effectiveWeight(OmegaRouter.Mechanism.CLASSIC) == 0.0,
                r2r.diagnosticsText());
        OmegaRouter r3r = new OmegaRouter(new Random(1));
        for (int i = 0; i < 3; i++)
            r3r.recordFailure(OmegaRouter.Mechanism.HLS, 100, "fallo");
        boolean picksClassic = true;
        for (int i = 0; i < 100; i++)
            if (r3r.pick(true, true) != OmegaRouter.Mechanism.CLASSIC)
                picksClassic = false;
        check("router 3 fallos enfrían solo HLS, CLASSIC sigue",
                r3r.cooled(OmegaRouter.Mechanism.HLS) && picksClassic
                        && r3r.effectiveWeight(OmegaRouter.Mechanism.HLS) == 0.0,
                r3r.diagnosticsText());
        // Rápido-inestable vs lento-estable: gana el estable.
        // CLASSIC: 50% fallo a 1 s. HLS: 0% fallo a 9 s.
        // Regla del router: integridad manda sobre latencia.
        OmegaRouter r4 = new OmegaRouter(new Random(3));
        for (int i = 0; i < 10; i++) {
            if (i % 2 == 0) r4.recordSuccess(OmegaRouter.Mechanism.CLASSIC, 1000, true, "ok");
            else r4.recordFailure(OmegaRouter.Mechanism.CLASSIC, 1000, "fallo");
            r4.recordSuccess(OmegaRouter.Mechanism.HLS, 9000, true, "ok");
        }
        check("router lento-estable gana a rápido-inestable",
                r4.effectiveWeight(OmegaRouter.Mechanism.HLS)
                        > r4.effectiveWeight(OmegaRouter.Mechanism.CLASSIC),
                r4.diagnosticsText());
        check("router sin mecanismos disponibles devuelve null (avisa, no fuerza)",
                new OmegaRouter().pick(false, false) == null, "null");
        // Persistencia de pesos.
        OmegaRouter r5 = new OmegaRouter();
        r5.restoreState(r4.exportState());
        check("router pesos persisten y se restauran",
                Math.abs(r5.weight(OmegaRouter.Mechanism.HLS)
                        - r4.weight(OmegaRouter.Mechanism.HLS)) < 0.02,
                r5.diagnosticsText());
        OmegaRouter rCorrupt = new OmegaRouter();
        rCorrupt.restoreState("{no es json;cw=basura");
        check("router restoreState corrupto conserva pesos por defecto",
                Math.abs(rCorrupt.effectiveWeight(OmegaRouter.Mechanism.CLASSIC) - 0.6) < 0.001
                        && Math.abs(rCorrupt.effectiveWeight(OmegaRouter.Mechanism.HLS) - 0.4) < 0.001,
                rCorrupt.diagnosticsText());
        check("validador integridad CLASSIC exacto",
                OmegaRouter.validateIntegrity(4_261_429, 4_261_429)
                        && !OmegaRouter.validateIntegrity(245_760, 4_261_429)
                        && OmegaRouter.validateIntegrity(1000, 0)
                        && !OmegaRouter.validateIntegrity(4_400_000, 4_261_429),
                "completa sí, truncada no, sin esperado no finge, de más tampoco");
        check("router pick con un solo mecanismo disponible",
                new OmegaRouter().pick(false, true) == OmegaRouter.Mechanism.HLS
                        && new OmegaRouter().pick(true, false)
                                == OmegaRouter.Mechanism.CLASSIC,
                "solo HLS -> HLS, solo CLASSIC -> CLASSIC");

        // ---- Cortacircuitos: extra mala no bloquea buenas ----
        OmegaExtractor exExtra = new OmegaExtractor();
        AtomicInteger extraCalls = new AtomicInteger();
        Set<String> attemptedRoutes =
                Collections.synchronizedSet(new HashSet<>());
        exExtra.setTransport((url, body, headers) -> {
            extraCalls.incrementAndGet();
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"clientName\":\"([^\"]+)\"").matcher(body);
            String clientName = m.find() ? m.group(1) : "?";
            attemptedRoutes.add(clientName);
            boolean good = GOOD_ROUTES.contains(clientName);
            if (good) return "{\"playabilityStatus\":{\"status\":\"UNPLAYABLE\","
                    + "\"reason\":\"sin audio en esta prueba\"}}";
            return "{\"playabilityStatus\":{\"status\":\"LOGIN_REQUIRED\","
                    + "\"reason\":\"Inicia sesión para confirmar que no eres un bot\"}}";
        });
        String extraMsg = "";
        try {
            exExtra.resolveAudio("vidInventado1", OmegaExtractor.Quality.AAC, null, true);
        } catch (OmegaExtractor.AudioResolveException e) { extraMsg = e.getMessage(); }
        // Comportamiento, no conteo: se intentaron rutas extra, su
        // anti-bot no abrió el circuito global y el mensaje lo dice.
        boolean triedExtra = attemptedRoutes.stream()
                .anyMatch(name -> !GOOD_ROUTES.contains(name));
        check("anti-bot de rutas extra NO abre circuito global",
                !exExtra.circuitOpen() && triedExtra
                        && extraMsg.contains("no bloquea las rutas buenas"),
                "rutas=" + attemptedRoutes + " circuito=" + exExtra.circuitOpen());
        // Buenas anti-bot sí abren el circuito con mensaje honesto.
        // Comportamiento: la 1a resolución abre el circuito y la 2a
        // no hace ni una petición más (sin acoplar al umbral exacto).
        OmegaExtractor exGood = new OmegaExtractor();
        AtomicInteger goodCalls = new AtomicInteger();
        exGood.setTransport((url, body, headers) -> {
            goodCalls.incrementAndGet();
            return "{\"playabilityStatus\":{\"status\":\"LOGIN_REQUIRED\","
                    + "\"reason\":\"Inicia sesión para confirmar que no eres un bot\"}}";
        });
        String goodMsg = "";
        try {
            exGood.resolveAudio("vidInventado1", OmegaExtractor.Quality.AAC, null, true);
        } catch (OmegaExtractor.AudioResolveException e) { goodMsg = e.getMessage(); }
        int callsAfterFirst = goodCalls.get();
        String goodMsg2 = "";
        try {
            exGood.resolveAudio("vidInventado1", OmegaExtractor.Quality.AAC, null, true);
        } catch (OmegaExtractor.AudioResolveException e) { goodMsg2 = e.getMessage(); }
        check("anti-bot de rutas buenas abre circuito y para sin pedir más",
                callsAfterFirst > 0 && goodCalls.get() == callsAfterFirst
                        && exGood.circuitOpen()
                        && goodMsg.contains("cortacircuitos")
                        && "anti-bot-buenas".equals(exGood.circuitReason())
                        && goodMsg2.contains("rutas buenas")
                        && goodMsg2.contains("No se rota identidad"),
                "llamadas=" + goodCalls.get() + " msg2=" + goodMsg2);

        // ---- Integración: manifiesto HLS guardado en Audio ----
        OmegaExtractor exHls = new OmegaExtractor();
        exHls.setTransport((url, body, headers) ->
                "{\"playabilityStatus\":{\"status\":\"OK\"},\"streamingData\":{"
                + "\"hlsManifestUrl\":\"https://example.invalid/master.m3u8\","
                + "\"adaptiveFormats\":[{\"mimeType\":\"audio/mp4\","
                + "\"url\":\"https://example.invalid/a?expire=9999999999\","
                + "\"bitrate\":131000,\"itag\":140,\"contentLength\":\"1000\"}]}}");
        OmegaExtractor.Audio a = exHls.resolveAudio("vidInventado1",
                OmegaExtractor.Quality.AAC, null, true);
        check("resolve guarda hlsManifestUrl junto al enlace clásico",
                a.hlsManifestUrl != null && a.hlsManifestUrl.contains("master.m3u8")
                        && "CLASSIC".equals(a.mechanism),
                "cliente=" + a.client + " mecanismo=" + a.mechanism);
        // Estado del extractor persiste el router.
        String state = exHls.exportState();
        OmegaExtractor exRestored = new OmegaExtractor();
        exRestored.setStateStore(new OmegaExtractor.StateStore() {
            public String load() { return state; }
            public void save(String s) { }
        });
        check("estado persiste router sin romper estado viejo",
                state.contains("\"router\"")
                        && exRestored.router() != null
                        && exRestored.diagnosticsText().contains("OMEGA ROUTER"),
                "router en estado y diagnóstico");
        // Estado viejo de verdad: sin campo router (migración).
        OmegaExtractor exOld = new OmegaExtractor();
        exOld.setStateStore(new OmegaExtractor.StateStore() {
            public String load() { return "{\"configVersion\":1}"; }
            public void save(String s) { }
        });
        check("estado viejo sin router crea router por defecto",
                exOld.router() != null
                        && Math.abs(exOld.router().effectiveWeight(
                                OmegaRouter.Mechanism.CLASSIC) - 0.6) < 0.001,
                exOld.router().diagnosticsText());
        // Estado corrupto: no rompe, pesos por defecto.
        OmegaExtractor exCorrupt = new OmegaExtractor();
        exCorrupt.setStateStore(new OmegaExtractor.StateStore() {
            public String load() { return "{no es json"; }
            public void save(String s) { }
        });
        check("estado corrupto no rompe el extractor y usa pesos por defecto",
                exCorrupt.router() != null
                        && exCorrupt.diagnosticsText().contains("OMEGA ROUTER")
                        && Math.abs(exCorrupt.router().effectiveWeight(
                                OmegaRouter.Mechanism.CLASSIC) - 0.6) < 0.001
                        && Math.abs(exCorrupt.router().effectiveWeight(
                                OmegaRouter.Mechanism.HLS) - 0.4) < 0.001,
                exCorrupt.router().diagnosticsText());

        // Transport que lanza IOException de red: se envuelve en
        // AudioResolveException de red, sin abrir circuito anti-bot.
        OmegaExtractor exNet = new OmegaExtractor();
        exNet.setTransport((url, body, headers) -> {
            throw new java.net.UnknownHostException("sin red en la prueba");
        });
        boolean netWrapped = false;
        String netMsg = "";
        try {
            exNet.resolveAudio("vidInventado1", OmegaExtractor.Quality.AAC, null, true);
        } catch (OmegaExtractor.AudioResolveException e) {
            netWrapped = e.networkFailure;
            netMsg = e.getMessage();
        }
        check("resolveAudio con IOException de red se envuelve como fallo de red",
                netWrapped && netMsg.contains("Sin conexión")
                        && !exNet.circuitOpen(),
                netMsg);

        System.out.println("RESUMEN ROUTER+HLS 2026-12-31: " + pass
                + " PASS, " + fail + " FAIL");
        if (fail > 0) System.exit(1);
    }
}
