package com.arias.alfamusic;

import com.arias.extractoromega.OmegaRouter;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Alfa 1.2: HLS principal (paralelo x2, reintento, escalón 233) + router. Offline. */
public final class AlfaHlsTest {
    static int pass, fail;
    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + " — " + detail);
        if (ok) pass++; else fail++;
    }

    /**
     * Bloque de test con reset automático: imposible olvidar el
     * resetForTests() y contaminar el bloque siguiente con el estado
     * estático de diagnóstico/fetchers de AlfaHls.
     */
    interface TestBody { void run() throws Exception; }
    static void test(String name, TestBody body) {
        AlfaHls.resetForTests();
        try { body.run(); }
        catch (Throwable t) { check(name, false, "excepción: " + t); }
    }

    static final String MASTER = HlsFixtures.MASTER_AUDIO_ONLY;
    static final int SEGMENT_COUNT = 12;
    static final int SEGMENT_BYTES = 100_000;
    static final int LOW_SEGMENT_BYTES = 40_000;
    static final double SEGMENT_DUR_SEC = 5.2;
    // Latencia dentro del rango normal: el router solo penaliza si
    // supera 3x la mediana con al menos 3 muestras previas.
    static final long NORMAL_LATENCY_MS = 2_000;

    static String media(int segments) {
        return HlsFixtures.media(segments, SEGMENT_DUR_SEC);
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("alfa-hls-test").toFile();

        test("HLS alta completa", () -> {
            // Fetchers sin red: manifiesto y segmentos de 100 KB.
            AlfaHls.textFetcher = (url, ua) -> url.contains("master") ? MASTER : media(SEGMENT_COUNT);
            AtomicInteger segCalls = new AtomicInteger();
            AlfaHls.byteFetcher = (url, ua) -> {
                segCalls.incrementAndGet();
                byte[] d = new byte[SEGMENT_BYTES];
                java.util.Arrays.fill(d, (byte) 7);
                return d;
            };
            File dest = new File(dir, "cancion.m4a");
            AtomicLong firstSegAt = new AtomicLong(-1);
            AlfaHls.Result r = AlfaHls.download("https://example.invalid/master.m3u8",
                    "IOS_PRODUCER", false, dest,
                    (done, total, sd, st) -> {
                        if (sd == 1) firstSegAt.set(done);
                    }, null, "ua");
            check("HLS alta completa 12/12 y pasa de 1 MB",
                    r.complete && r.segmentsDone == SEGMENT_COUNT && r.bytes == (long) SEGMENT_COUNT * SEGMENT_BYTES
                            && AlfaHls.passed1Mb && dest.isFile(),
                    r.bytes + " bytes, modo " + AlfaHls.parallelMode);
            check("Arranque avisado con el primer segmento",
                    firstSegAt.get() == SEGMENT_BYTES, "primer aviso a " + firstSegAt.get());
            check("Diagnóstico distingue HLS principal y manifiesto",
                    AlfaHls.diagnosticText("OMEGA ROUTER").contains("HLS principal")
                            && AlfaHls.diagnosticText("").contains("IOS_PRODUCER"),
                    AlfaHls.manifestOrigin);
        });

        test("Reintento por segmento", () -> {
            // Un segmento falla una vez: reintento solo de ese, cae a secuencial.
            AlfaHls.textFetcher = (url, ua) -> url.contains("master") ? MASTER : media(SEGMENT_COUNT);
            AtomicInteger failOnce = new AtomicInteger(1);
            AlfaHls.byteFetcher = (url, ua) -> {
                if (url.contains("seg3") && failOnce.getAndDecrement() > 0)
                    throw new java.io.IOException("corte inducido");
                return new byte[SEGMENT_BYTES];
            };
            File dest2 = new File(dir, "cancion2.m4a");
            AlfaHls.Result r2 = AlfaHls.download("https://example.invalid/master.m3u8",
                    "IOS_PRODUCER", false, dest2, null, null, "ua");
            check("Reintento por segmento sin reiniciar la canción",
                    r2.complete && AlfaHls.retries >= 1
                            && AlfaHls.parallelMode.startsWith("secuencial"),
                    "reintentos " + AlfaHls.retries + ", " + AlfaHls.parallelMode);
        });

        test("Escalón a 233 por atascos", () -> {
            // Dos atascos seguidos en alta: StallException para escalón 233.
            AlfaHls.textFetcher = (url, ua) -> url.contains("master") ? MASTER : media(SEGMENT_COUNT);
            AlfaHls.byteFetcher = (url, ua) -> { throw new java.io.IOException("sin red"); };
            boolean stalled = false;
            try {
                AlfaHls.download("https://example.invalid/master.m3u8",
                        "IOS_PRODUCER", false, new File(dir, "c3.m4a"), null, null, "ua");
            } catch (AlfaHls.StallException e) { stalled = true; }
            check("Dos atascos en alta lanzan escalón a 233", stalled,
                    "atascos " + AlfaHls.stalls);
        });

        test("Baja 233 de emergencia", () -> {
            // No-contaminación: el reset del wrapper dejó el diagnóstico
            // limpio antes de descargar (el bloque anterior dejó atascos).
            check("Sin contaminación del bloque anterior antes de descargar",
                    AlfaHls.stalls == 0 && AlfaHls.retries == 0
                            && AlfaHls.lastFailure.isEmpty(),
                    "atascos " + AlfaHls.stalls + ", reintentos " + AlfaHls.retries
                            + ", fallo '" + AlfaHls.lastFailure + "'");
            AlfaHls.textFetcher = (url, ua) -> url.contains("master") ? MASTER : media(SEGMENT_COUNT);
            AlfaHls.byteFetcher = (url, ua) -> new byte[LOW_SEGMENT_BYTES];
            AlfaHls.Result r3 = AlfaHls.download("https://example.invalid/master.m3u8",
                    "IOS_PRODUCER", true, new File(dir, "c4.m4a"), null, null, "ua");
            // Comportamiento: la baja completa en 233. Que hoy no
            // reintente es detalle de implementación, no se afirma.
            check("Baja 233 de emergencia completa",
                    r3.complete && r3.itag == 233,
                    "itag " + r3.itag + ", atascos " + AlfaHls.stalls
                            + ", reintentos " + AlfaHls.retries);
        });

        test("Playlist en vivo", () -> {
            // Playlist en vivo (sin ENDLIST): no se cose a archivo.
            AlfaHls.textFetcher = (url, ua) -> url.contains("master") ? MASTER
                    : HlsFixtures.media(SEGMENT_COUNT, SEGMENT_DUR_SEC, false);
            AlfaHls.byteFetcher = (url, ua) -> new byte[SEGMENT_BYTES];
            boolean liveRejected = false;
            try {
                AlfaHls.download("https://example.invalid/master.m3u8",
                        "IOS_PRODUCER", false, new File(dir, "vivo.m4a"), null, null, "ua");
            } catch (IllegalStateException e) {
                liveRejected = String.valueOf(e.getMessage()).contains("en vivo");
            }
            check("Playlist en vivo se rechaza para descarga",
                    liveRejected && AlfaHls.lastFailure.contains("en vivo"),
                    "fallo exacto: " + AlfaHls.lastFailure);
        });

        test("Router aprende", () -> {
            // Router aprende: HLS sube de peso tras éxitos.
            OmegaRouter router = new OmegaRouter(new java.util.Random(42));
            double before = router.effectiveWeight(OmegaRouter.Mechanism.HLS);
            for (int i = 0; i < 5; i++)
                router.recordSuccess(OmegaRouter.Mechanism.HLS, NORMAL_LATENCY_MS, true, "ok");
            double after = router.effectiveWeight(OmegaRouter.Mechanism.HLS);
            check("Router aprende y HLS gana peso", after > before,
                    before + " -> " + after + " · " + router.diagnosticsText());
        });

        System.out.println("\n" + pass + " PASS, " + fail + " FAIL");
        if (fail > 0) System.exit(1);
    }
}
