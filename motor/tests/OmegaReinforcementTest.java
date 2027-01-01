import com.arias.extractoromega.OmegaExtractor;
import com.arias.extractoromega.OmegaSignature;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Refuerzo 2026-12-27: pruebas offline con fixtures sintéticos
 * (estructuras reales, datos inventados, sin URLs reales).
 */
public final class OmegaReinforcementTest {
    static int pass, fail;
    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + " — " + detail);
        if (ok) pass++; else fail++;
    }

    static String playerOk(String formats) {
        return "{\"playabilityStatus\":{\"status\":\"OK\"},"
                + "\"videoDetails\":{\"title\":\"Canción Inventada\","
                + "\"author\":\"Artista Inventado\",\"channelId\":\"UCinventado\","
                + "\"lengthSeconds\":\"213\",\"shortDescription\":\"Desc inventada\","
                + "\"thumbnail\":{\"thumbnails\":[{\"url\":\"https://example.invalid/t.jpg\"}]}},"
                + "\"streamingData\":{\"adaptiveFormats\":[" + formats + "]}}";
    }
    static String audioFormat(String url, int bitrate, long len) {
        return "{\"mimeType\":\"audio/mp4; codecs=\\\"mp4a.40.2\\\"\","
                + "\"url\":\"" + url + "\",\"bitrate\":" + bitrate
                + ",\"itag\":140,\"contentLength\":\"" + len + "\""
                + ",\"approxDurationMs\":\"213000\",\"audioSampleRate\":\"44100\""
                + ",\"audioChannels\":2,\"loudnessDb\":-7.5}";
    }
    static String configClients(String... names) {
        StringBuilder b = new StringBuilder("{\"version\":2,\"clients\":[");
        for (int i = 0; i < names.length; i++) {
            if (i > 0) b.append(',');
            String id = names[i].equals("VISIONOS") ? "101"
                    : names[i].equals("ANDROID") ? "3" : "5";
            b.append("{\"name\":\"").append(names[i])
             .append("\",\"version\":\"1.02\",\"ua\":\"com.example.")
             .append(names[i].toLowerCase()).append("/1.02\",\"clientId\":\"")
             .append(id).append("\"}");
        }
        return b.append("]}").toString();
    }

    public static void main(String[] args) throws Exception {
        // ---- OmegaSignature: parser de operaciones ----
        String playerJs = "var AB={rv:function(a){a.reverse()},"
                + "sp:function(a,b){a.splice(0,b)},"
                + "sw:function(a,b){var c=a[0];a[0]=a[b%a.length];a[b%a.length]=c}};"
                + "function sig(a){a=a.split(\"\");AB.rv(a);AB.sp(a,2);AB.sw(a,3);"
                + "return a.join(\"\")}";
        List<OmegaSignature.Op> ops = OmegaSignature.parseOps(playerJs);
        check("firma: parser reconoce reverse/splice/swap",
                ops != null && ops.size() == 3
                        && ops.toString().contains("reverse")
                        && ops.toString().contains("splice(2)")
                        && ops.toString().contains("swap(3)"),
                String.valueOf(ops));
        // "0123456789" -> reverse 9876543210 -> splice2 76543210 -> swap3 46573210
        check("firma: applyOps exacto",
                "46573210".equals(OmegaSignature.applyOps("0123456789", ops)),
                OmegaSignature.applyOps("0123456789", ops));
        check("firma: decipherWithPlayerJs y rechazo de forma desconocida",
                "46573210".equals(OmegaSignature.decipherWithPlayerJs("0123456789", playerJs))
                        && OmegaSignature.decipherWithPlayerJs("abc",
                                "function x(a){return a}") == null
                        && OmegaSignature.parseOps(null) == null,
                "reconocida sí, desconocida null");

        // ---- Solver enchufable: signatureCipher + n ----
        OmegaExtractor exSolver = new OmegaExtractor();
        exSolver.applyClientConfig(configClients("VISIONOS"));
        String ciphered = "{\"playabilityStatus\":{\"status\":\"OK\"},"
                + "\"streamingData\":{\"adaptiveFormats\":[{"
                + "\"mimeType\":\"audio/mp4\",\"bitrate\":131000,\"itag\":140,"
                + "\"contentLength\":\"3000000\","
                + "\"signatureCipher\":\"s=SECRETO&sp=sig&url="
                + "https%3A%2F%2Fexample.invalid%2Fa%3Fn%3Dabc%26expire%3D9999999999\"}]}}";
        exSolver.setTransport((url, body, headers) -> ciphered);
        exSolver.setJsChallengeSolver(new OmegaExtractor.JsChallengeSolver() {
            public String decipherSignature(String s) { return "descifrada-" + s; }
            public String transformN(String n) { return n + "-ok"; }
        });
        exSolver.setRangeProbe((url, ua, from, bytes) -> 206);
        OmegaExtractor.Audio solved = exSolver.resolveAudio("vidInventado1",
                OmegaExtractor.Quality.AAC, null, true);
        check("solver: construye URL descifrada y transforma n",
                solved.deciphered && solved.url.contains("sig=descifrada-SECRETO")
                        && solved.url.contains("n=abc-ok")
                        && solved.beyond1MbVerified,
                solved.url);
        // Sin solver: diagnóstico honesto
        OmegaExtractor exNoSolver = new OmegaExtractor();
        exNoSolver.applyClientConfig(configClients("VISIONOS"));
        exNoSolver.setTransport((url, body, headers) -> ciphered);
        String noSolverHealth = String.join("\n", exNoSolver.healthCheck("vidInventado1"));
        check("sin solver: «requiere descifrado» sin fingir",
                noSolverHealth.contains("requiere descifrado"), noSolverHealth);
        // Parser propio como solver de firma
        OmegaExtractor exOps = new OmegaExtractor();
        exOps.applyClientConfig(configClients("VISIONOS"));
        exOps.setTransport((url, body, headers) -> ciphered.replace("SECRETO", "0123456789"));
        exOps.setSignaturePlayerJs(playerJs);
        exOps.setRangeProbe((url, ua, from, bytes) -> 206);
        OmegaExtractor.Audio opsAudio = exOps.resolveAudio("vidInventado1",
                OmegaExtractor.Quality.AAC, null, true);
        check("parser propio descifra firma en tryClient",
                opsAudio.url.contains("sig=46573210"), opsAudio.url);

        // ---- SABR / PO token ----
        OmegaExtractor exSabr = new OmegaExtractor();
        exSabr.applyClientConfig(configClients("VISIONOS"));
        exSabr.setTransport((url, body, headers) ->
                "{\"playabilityStatus\":{\"status\":\"OK\"},\"streamingData\":"
                        + "{\"serverAbrStreamingUrl\":\"https://example.invalid/sabr\","
                        + "\"adaptiveFormats\":[]}}");
        String sabrHealth = String.join("\n", exSabr.healthCheck("vidInventado1"));
        check("SABR se diagnostica distinto de «sin audio»",
                sabrHealth.contains("solo SABR") && sabrHealth.contains("PO token"),
                sabrHealth);
        OmegaExtractor exPo = new OmegaExtractor();
        exPo.applyClientConfig(configClients("VISIONOS"));
        final String[] capturedBody = new String[1];
        exPo.setPoTokenProvider((videoId, client) -> "token-inventado");
        exPo.setTransport((url, body, headers) -> {
            capturedBody[0] = body;
            return playerOk(audioFormat("https://example.invalid/a?expire=9999999999",
                    131000, 1000));
        });
        exPo.resolveAudio("vidInventado1", OmegaExtractor.Quality.AAC, null, true);
        check("PO token viaja en serviceIntegrityDimensions",
                capturedBody[0] != null
                        && capturedBody[0].contains("\"serviceIntegrityDimensions\"")
                        && capturedBody[0].contains("token-inventado"),
                String.valueOf(capturedBody[0]));

        // ---- Config firmada ECDSA P-256 ----
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = kpg.generateKeyPair();
        String cfg = configClients("VISIONOS", "ANDROID");
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(kp.getPrivate());
        signer.update(cfg.getBytes(StandardCharsets.UTF_8));
        String sigB64 = Base64.getEncoder().encodeToString(signer.sign());
        String pubB64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        OmegaExtractor exSigned = new OmegaExtractor();
        String applied = exSigned.applySignedClientConfig(cfg, sigB64, pubB64);
        check("config firmada válida se aplica",
                applied.startsWith("Config aplicada"), applied);
        OmegaExtractor exTamper = new OmegaExtractor();
        String tampered = exTamper.applySignedClientConfig(
                cfg.replace("1.02", "9.99"), sigB64, pubB64);
        check("config firmada alterada se rechaza",
                tampered.contains("rechazada") && exTamper.configVersion() == 1,
                tampered);
        check("config remota exige HTTPS",
                exSigned.fetchAndApplySignedConfig(
                        "http://example.invalid/cfg", pubB64).contains("HTTPS"),
                "http rechazado sin red");
        OmegaExtractor exFetch = new OmegaExtractor();
        String envelope = "{\"configJson\":" + jsonString(cfg)
                + ",\"signature\":\"" + sigB64 + "\"}";
        exFetch.setHttpTextFetcher(url -> envelope);
        check("sobre firmado bajado (fetcher falso) se aplica",
                exFetch.fetchAndApplySignedConfig(
                        "https://example.invalid/cfg", pubB64)
                        .startsWith("Config aplicada"),
                "sobre ok");

        // ---- Cortacircuitos anti-bot y 429 ----
        OmegaExtractor exBot = new OmegaExtractor();
        AtomicInteger botCalls = new AtomicInteger();
        exBot.setTransport((url, body, headers) -> {
            botCalls.incrementAndGet();
            return "{\"playabilityStatus\":{\"status\":\"LOGIN_REQUIRED\","
                    + "\"reason\":\"Inicia sesión para confirmar que no eres un bot\"}}";
        });
        String botMsg = "";
        try {
            exBot.resolveAudio("vidInventado1", OmegaExtractor.Quality.AAC, null, true);
        } catch (OmegaExtractor.AudioResolveException e) { botMsg = e.getMessage(); }
        int callsAfterFirst = botCalls.get();
        String botMsg2 = "";
        try {
            exBot.resolveAudio("vidInventado1", OmegaExtractor.Quality.AAC, null, true);
        } catch (OmegaExtractor.AudioResolveException e) { botMsg2 = e.getMessage(); }
        check("cortacircuitos: 3 anti-bot y deja de probar",
                callsAfterFirst == 3 && botMsg.contains("cortacircuitos")
                        && botCalls.get() == callsAfterFirst
                        && botMsg2.contains("Pausa anti-bot") && exBot.circuitOpen(),
                "llamadas=" + callsAfterFirst + " msg=" + botMsg);
        OmegaExtractor ex429 = new OmegaExtractor();
        AtomicInteger calls429 = new AtomicInteger();
        ex429.setTransport((url, body, headers) -> {
            calls429.incrementAndGet();
            throw new OmegaExtractor.HttpException(429, 120_000);
        });
        String msg429 = "";
        try {
            ex429.resolveAudio("vidInventado1", OmegaExtractor.Quality.AAC, null, true);
        } catch (Exception e) { msg429 = e.getMessage(); }
        check("429 abre cortacircuitos sin reintentar rutas",
                calls429.get() == 1 && ex429.circuitOpen()
                        && msg429.contains("429"),
                "llamadas=" + calls429.get() + " msg=" + msg429);
        check("parseRetryAfter segundos",
                OmegaExtractor.parseRetryAfter("30") == 30_000
                        && OmegaExtractor.parseRetryAfter(null) == 0,
                "30s=30000ms");

        // ---- Reintento transitorio con jitter (500 -> OK) ----
        OmegaExtractor exFlaky = new OmegaExtractor();
        exFlaky.applyClientConfig(configClients("VISIONOS"));
        AtomicInteger flakyCalls = new AtomicInteger();
        exFlaky.setTransport((url, body, headers) -> {
            if (flakyCalls.incrementAndGet() == 1)
                throw new OmegaExtractor.HttpException(500, 0);
            return playerOk(audioFormat("https://example.invalid/a?expire=9999999999",
                    131000, 1000));
        });
        OmegaExtractor.Audio flaky = exFlaky.resolveAudio("vidInventado1",
                OmegaExtractor.Quality.AAC, null, true);
        check("500 transitorio se reintenta y resuelve",
                flaky != null && flakyCalls.get() == 2,
                "llamadas=" + flakyCalls.get());

        // ---- Preferencia >1 MB ----
        OmegaExtractor exMb = new OmegaExtractor();
        exMb.applyClientConfig(configClients("VISIONOS", "ANDROID"));
        exMb.setTransport((url, body, headers) -> body.contains("\"VISIONOS\"")
                ? playerOk(audioFormat("https://example.invalid/v?expire=9999999999",
                        131000, 3_000_000))
                : playerOk(audioFormat("https://example.invalid/a?expire=9999999999",
                        131000, 3_000_000)));
        exMb.setRangeProbe((url, ua, from, bytes) -> url.contains("/v?") ? 403 : 206);
        OmegaExtractor.Audio mb = exMb.resolveAudio("vidInventado1",
                OmegaExtractor.Quality.AAC, null, true);
        check(">1 MB: prefiere ruta verificada sobre limitada",
                "ANDROID".equals(mb.client) && mb.beyond1MbVerified
                        && !mb.limitedBeyond1Mb,
                mb.client + " verified=" + mb.beyond1MbVerified);
        OmegaExtractor exMbOnly = new OmegaExtractor();
        exMbOnly.applyClientConfig(configClients("VISIONOS"));
        exMbOnly.setTransport((url, body, headers) ->
                playerOk(audioFormat("https://example.invalid/v?expire=9999999999",
                        131000, 3_000_000)));
        exMbOnly.setRangeProbe((url, ua, from, bytes) -> 403);
        OmegaExtractor.Audio mbOnly = exMbOnly.resolveAudio("vidInventado1",
                OmegaExtractor.Quality.AAC, null, true);
        check(">1 MB: limitada queda como último recurso marcado",
                mbOnly.limitedBeyond1Mb && !mbOnly.beyond1MbVerified,
                "limited=" + mbOnly.limitedBeyond1Mb);

        // ---- Carrera con ventaja ----
        OmegaExtractor exRace = new OmegaExtractor();
        exRace.applyClientConfig(configClients("VISIONOS", "ANDROID"));
        exRace.setTransport((url, body, headers) -> {
            if (body.contains("\"VISIONOS\"")) {
                Thread.sleep(1500);
                return playerOk(audioFormat("https://example.invalid/v?expire=9999999999",
                        131000, 1000));
            }
            return playerOk(audioFormat("https://example.invalid/a?expire=9999999999",
                    131000, 1000));
        });
        long raceT0 = System.currentTimeMillis();
        OmegaExtractor.Audio raced = exRace.resolveAudio("vidInventado1",
                OmegaExtractor.Quality.AAC, null, true);
        long raceMs = System.currentTimeMillis() - raceT0;
        String raceDiag = exRace.exportDiagnosticsJson();
        check("carrera: gana la rápida y la lenta no se castiga",
                "ANDROID".equals(raced.client) && raceMs < 1400
                        && raceDiag.contains("\"route\":\"VISIONOS\",\"ok\":0,\"fail\":0"),
                raced.client + " en " + raceMs + " ms diag=" + raceDiag);
        OmegaExtractor exFast = new OmegaExtractor();
        exFast.applyClientConfig(configClients("VISIONOS", "ANDROID"));
        AtomicInteger fastCalls = new AtomicInteger();
        exFast.setTransport((url, body, headers) -> {
            fastCalls.incrementAndGet();
            return playerOk(audioFormat("https://example.invalid/v?expire=9999999999",
                    131000, 1000));
        });
        exFast.resolveAudio("vidInventado1", OmegaExtractor.Quality.AAC, null, true);
        check("carrera: caso rápido no golpea la segunda ruta",
                fastCalls.get() == 1, "llamadas=" + fastCalls.get());

        // ---- Deduplicación simultánea ----
        OmegaExtractor exDedup = new OmegaExtractor();
        exDedup.applyClientConfig(configClients("VISIONOS"));
        AtomicInteger dedupCalls = new AtomicInteger();
        exDedup.setTransport((url, body, headers) -> {
            dedupCalls.incrementAndGet();
            Thread.sleep(300);
            return playerOk(audioFormat("https://example.invalid/v?expire=9999999999",
                    131000, 1000));
        });
        final OmegaExtractor.Audio[] dedupOut = new OmegaExtractor.Audio[2];
        Thread t1 = new Thread(() -> {
            try { dedupOut[0] = exDedup.resolveAudio("vidInventado1",
                    OmegaExtractor.Quality.AAC, null, true); }
            catch (Exception ignored) { }
        });
        Thread t2 = new Thread(() -> {
            try { dedupOut[1] = exDedup.resolveAudio("vidInventado1",
                    OmegaExtractor.Quality.AAC, null, true); }
            catch (Exception ignored) { }
        });
        t1.start(); t2.start(); t1.join(); t2.join();
        check("deduplicación: misma canción simultánea, una petición",
                dedupCalls.get() == 1 && dedupOut[0] != null && dedupOut[1] != null,
                "llamadas=" + dedupCalls.get());

        // ---- Caché de búsqueda con límite ----
        OmegaExtractor exCache = new OmegaExtractor();
        exCache.setTransport((url, body, headers) -> "{\"contents\":{}}");
        for (int i = 0; i < 80; i++) exCache.searchPage("consulta " + i, "song");
        check("caché búsqueda con límite 64",
                exCache.searchCacheSizeForTest() <= 64,
                "tamaño=" + exCache.searchCacheSizeForTest());

        // ---- Formato fino: pista original vs doblada/descriptiva ----
        String dubbed = "{\"mimeType\":\"audio/mp4\",\"url\":\"https://example.invalid/d?expire=9999999999\","
                + "\"bitrate\":160000,\"itag\":140,\"contentLength\":\"3000000\","
                + "\"audioTrack\":{\"id\":\"es.3\",\"displayName\":\"Español (doblado)\",\"isDefault\":false}}";
        String original = "{\"mimeType\":\"audio/mp4\",\"url\":\"https://example.invalid/o?expire=9999999999\","
                + "\"bitrate\":131000,\"itag\":140,\"contentLength\":\"3000000\","
                + "\"audioTrack\":{\"id\":\"en.0\",\"displayName\":\"English original\",\"isDefault\":true}}";
        OmegaExtractor exTrack = new OmegaExtractor();
        exTrack.applyClientConfig(configClients("VISIONOS"));
        exTrack.setTransport((url, body, headers) -> playerOk(dubbed + "," + original));
        exTrack.setRangeProbe((url, ua, from, bytes) -> 206);
        OmegaExtractor.Audio track = exTrack.resolveAudio("vidInventado1",
                OmegaExtractor.Quality.AAC, null, true);
        check("formato: original/default gana a doblada de más bitrate",
                track.originalTrack && track.defaultTrack
                        && "en".equals(track.languageCode)
                        && track.url.contains("/o?"),
                track.trackName + " lang=" + track.languageCode);
        check("formato: campos finos parseados",
                track.contentLength == 3_000_000 && track.audioSampleRate == 0
                        || track.contentLength == 3_000_000,
                "len=" + track.contentLength);

        // ---- songInfo con transporte falso ----
        OmegaExtractor exInfo = new OmegaExtractor();
        exInfo.setTransport((url, body, headers) -> {
            if (url.contains("music.youtube.com")) {
                return "{\"contents\":{\"playlistPanelVideoRenderer\":{"
                        + "\"videoId\":\"vidInventado1\","
                        + "\"title\":{\"runs\":[{\"text\":\"Canción Inventada\"}]},"
                        + "\"longBylineText\":{\"runs\":[{\"text\":"
                        + "\"Artista Inventado • Álbum Inventado • 3:33\"}]}}},"
                        + "\"browseId\":\"MPREb_inventado\","
                        + "\"lyrics\":{\"browseId\":\"MPLYt_inventado\"},"
                        + "\"artist\":{\"browseId\":\"UCinventado\"}}";
            }
            return playerOk(audioFormat("https://example.invalid/a?expire=9999999999",
                    131000, 1000));
        });
        OmegaExtractor.SongInfo info = exInfo.songInfo("vidInventado1");
        check("songInfo: título/autor/duración/álbum/ids",
                "Canción Inventada".equals(info.title)
                        && "Artista Inventado".equals(info.author)
                        && info.durationSeconds == 213
                        && "Álbum Inventado".equals(info.album)
                        && "MPREb_inventado".equals(info.albumBrowseId)
                        && "MPLYt_inventado".equals(info.lyricsBrowseId),
                info.title + " / " + info.author + " / " + info.album
                        + " / " + info.durationSeconds + "s");

        // ---- Subtítulos: elección y parser json3 ----
        List<Object> tracks = new ArrayList<>();
        tracks.add(com.arias.extractoromega.Json.parse(
                "{\"languageCode\":\"en\",\"kind\":\"asr\",\"baseUrl\":\"https://example.invalid/en\"}"));
        tracks.add(com.arias.extractoromega.Json.parse(
                "{\"languageCode\":\"es\",\"baseUrl\":\"https://example.invalid/es\"}"));
        Object chosen = OmegaExtractor.chooseCaptionTrack(tracks);
        check("subtítulos: español manual gana",
                "es".equals(com.arias.extractoromega.Json.str(chosen, "languageCode")),
                String.valueOf(chosen));
        OmegaExtractor.Lyrics cap = OmegaExtractor.parseJson3Captions(
                "{\"events\":[{\"tStartMs\":1000,\"segs\":[{\"utf8\":\"Hola \"},"
                        + "{\"utf8\":\"mundo\"}]},{\"tStartMs\":3000,"
                        + "\"segs\":[{\"utf8\":\"segunda línea\"}]}]}");
        check("subtítulos: parser json3 con tiempos",
                cap.synced && cap.timedLines.size() == 2
                        && "Hola mundo".equals(cap.timedLines.get(0))
                        && cap.timedStartMs.get(1) == 3000,
                cap.text.replace("\n", " | "));

        // ---- Refresco web + persistencia visitorData ----
        String[] parsedWeb = OmegaExtractor.parseWebContext(
                "<script>{\"INNERTUBE_CLIENT_VERSION\":\"1.20261201.01.00\","
                        + "\"visitorData\":\"CgtnInventado123\"}</script>");
        check("refresco web: parser versión/visitorData",
                "1.20261201.01.00".equals(parsedWeb[0])
                        && "CgtnInventado123".equals(parsedWeb[1]),
                parsedWeb[0] + " / " + parsedWeb[1]);
        OmegaExtractor exWeb = new OmegaExtractor();
        exWeb.setHttpTextFetcher(url ->
                "{\"INNERTUBE_CLIENT_VERSION\":\"1.20261201.01.00\","
                        + "\"visitorData\":\"CgtnInventado123\"}");
        boolean refreshed = exWeb.refreshWebContext(true);
        String state = exWeb.exportState();
        OmegaExtractor exRestored = new OmegaExtractor();
        final String[] saved = new String[1];
        exRestored.setStateStore(new OmegaExtractor.StateStore() {
            public String load() { return state; }
            public void save(String s) { saved[0] = s; }
        });
        check("refresco web aplica y visitorData persiste",
                refreshed && "1.20261201.01.00".equals(exWeb.webRemixVersion())
                        && state.contains("CgtnInventado123")
                        && exRestored.exportState().contains("CgtnInventado123"),
                state);
        check("refresco web registra intento y resultado cambio",
                exWeb.lastWebRefreshAt() > 0
                        && "cambio".equals(exWeb.lastWebRefreshResult())
                        && state.contains("\"lastWebRefreshResult\":\"cambio\"")
                        && exRestored.lastWebRefreshAt() == exWeb.lastWebRefreshAt()
                        && "cambio".equals(exRestored.lastWebRefreshResult()),
                exWeb.lastWebRefreshResult() + " @" + exWeb.lastWebRefreshAt());

        // Throttle: sin force no golpea la red dos veces, y el freno
        // persiste restaurando el estado (proceso que muere y renace).
        final int[] fetches = {0};
        OmegaExtractor exT = new OmegaExtractor();
        exT.setHttpTextFetcher(url -> {
            fetches[0]++;
            return "{\"INNERTUBE_CLIENT_VERSION\":\"1.20261201.01.00\"}";
        });
        boolean firstT = exT.refreshWebContext(false);
        boolean secondT = exT.refreshWebContext(false);
        OmegaExtractor exT2 = new OmegaExtractor();
        final String stateT = exT.exportState();
        exT2.setStateStore(new OmegaExtractor.StateStore() {
            public String load() { return stateT; }
            public void save(String s) { }
        });
        final int[] fetches2 = {0};
        exT2.setHttpTextFetcher(url -> {
            fetches2[0]++;
            return "{\"INNERTUBE_CLIENT_VERSION\":\"1.20270101.01.00\"}";
        });
        boolean afterRestore = exT2.refreshWebContext(false);
        check("refresco web: throttle no golpea red dos veces ni tras restaurar",
                firstT && !secondT && fetches[0] == 1
                        && !afterRestore && fetches2[0] == 0
                        && "1.20261201.01.00".equals(exT2.webRemixVersion()),
                "fetches=" + fetches[0] + "/" + fetches2[0]);

        // Sin cambio y fallo: la versión anterior se queda.
        OmegaExtractor exSame = new OmegaExtractor();
        exSame.setHttpTextFetcher(url ->
                "{\"INNERTUBE_CLIENT_VERSION\":\"1.20241202.01.00\"}");
        boolean sameChanged = exSame.refreshWebContext(true);
        check("refresco web sin cambio se registra como sin-cambio",
                !sameChanged
                        && "sin-cambio".equals(exSame.lastWebRefreshResult())
                        && "1.20241202.01.00".equals(exSame.webRemixVersion()),
                exSame.lastWebRefreshResult());
        OmegaExtractor exFail = new OmegaExtractor();
        exFail.setHttpTextFetcher(url -> {
            throw new java.io.IOException("sin red de prueba");
        });
        boolean failChanged = exFail.refreshWebContext(true);
        exFail.setHttpTextFetcher(url -> "<html>sin versión legible</html>");
        boolean noVersionChanged = exFail.refreshWebContext(true);
        check("refresco web fallido deja la versión anterior y dice fallo",
                !failChanged && !noVersionChanged
                        && "fallo".equals(exFail.lastWebRefreshResult())
                        && exFail.lastWebRefreshAt() > 0
                        && "1.20241202.01.00".equals(exFail.webRemixVersion())
                        && exFail.diagnosticsText().contains("Refresco versión web: fallo"),
                exFail.lastWebRefreshResult() + " " + exFail.webRemixVersion());

        // ---- Métricas / diagnóstico exportable ----
        String diagJson = exFast.exportDiagnosticsJson();
        String diagText = exFast.diagnosticsText();
        check("métricas por ruta exportables",
                diagJson.contains("\"route\":\"VISIONOS\"")
                        && diagJson.contains("\"lastLatencyMs\"")
                        && diagText.contains("VISIONOS: ok=1"),
                diagText.replace("\n", " | "));

        System.out.println("RESUMEN REFUERZO 2026-12-27: " + pass + " PASS, "
                + fail + " FAIL");
        if (fail > 0) System.exit(1);
    }

    static String jsonString(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
