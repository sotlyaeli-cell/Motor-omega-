import com.arias.extractoromega.OmegaExtractor;
import com.arias.extractoromega.OmegaSearch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Pruebas deterministas 0.5 (sin red real): OmegaSearch (enlaces,
 * corrección Jahneration, ranking/dedupe, etiquetas) y los refuerzos de
 * OmegaExtractor con transporte simulado (searchAll tolerante a fallos,
 * searchVideos con filtro, correctionSuggestion, healthCheck que limpia
 * enfriamiento, config estricta y parser de signatureCipher/n-param).
 *
 * Compilar y correr:
 *   javac -d /tmp/omega-test \
 *     app/src/main/java/com/arias/extractoromega/Json.java \
 *     app/src/main/java/com/arias/extractoromega/OmegaSearch.java \
 *     app/src/main/java/com/arias/extractoromega/OmegaExtractor.java \
 *     tests/OmegaSearchTest.java
 *   java -cp /tmp/omega-test OmegaSearchTest
 */
public final class OmegaSearchTest {
    static int pass, fail;

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + " — " + detail);
        if (ok) pass++; else fail++;
    }

    static OmegaExtractor.Item item(String type, String id, String browseId,
                                    String title, String subtitle) {
        OmegaExtractor.Item it = new OmegaExtractor.Item();
        it.type = type;
        it.id = id;
        it.browseId = browseId;
        it.title = title;
        it.subtitle = subtitle;
        return it;
    }

    // ---------- JSON de búsqueda simulado ----------
    static String flex(String text) {
        return "{\"musicResponsiveListItemFlexColumnRenderer\":{\"text\":"
                + "{\"runs\":[{\"text\":\"" + text + "\"}]}}}";
    }

    static String songRenderer(String title, String subtitle, String videoId) {
        return "{\"musicResponsiveListItemRenderer\":{\"flexColumns\":["
                + flex(title) + "," + flex(subtitle)
                + "],\"playlistItemData\":{\"videoId\":\"" + videoId + "\"}}}";
    }

    static String albumRenderer(String title, String subtitle, String browseId) {
        return "{\"musicResponsiveListItemRenderer\":{\"flexColumns\":["
                + flex(title) + "," + flex(subtitle)
                + "],\"navigationEndpoint\":{\"browseEndpoint\":{\"browseId\":\""
                + browseId + "\",\"browseEndpointContextSupportedConfigs\":"
                + "{\"browseEndpointContextMusicConfig\":{\"pageType\":"
                + "\"MUSIC_PAGE_TYPE_ALBUM\"}}}}}}";
    }

    static String searchJson(String... renderers) {
        return "{\"contents\":{\"sectionListRenderer\":{\"contents\":["
                + "{\"musicShelfRenderer\":{\"title\":{\"runs\":[{\"text\":"
                + "\"Resultados\"}]},\"contents\":["
                + String.join(",", renderers) + "]}}]}}}";
    }

    static final String AUDIO_OK = "{\"playabilityStatus\":{\"status\":\"OK\"},"
            + "\"streamingData\":{\"adaptiveFormats\":[{\"mimeType\":"
            + "\"audio/mp4; codecs=\\\"mp4a.40.2\\\"\",\"url\":"
            + "\"https://example.invalid/audio?expire=9999999999\","
            + "\"bitrate\":131000,\"itag\":140}]}}";
    static final String BOT = "{\"playabilityStatus\":"
            + "{\"status\":\"LOGIN_REQUIRED\",\"reason\":\"bot\"}}";
    static final String CIPHERED = "{\"playabilityStatus\":{\"status\":\"OK\"},"
            + "\"streamingData\":{\"adaptiveFormats\":[{\"mimeType\":\"audio/mp4\","
            + "\"signatureCipher\":\"s=ABC%3D&sp=sig&url="
            + "https%3A%2F%2Fexample.invalid%2Fv\",\"bitrate\":131000,"
            + "\"itag\":140}]}}";

    public static void main(String[] args) throws Exception {
        // ===== parseLink =====
        OmegaSearch.Link l1 = OmegaSearch.parseLink(
                "https://www.youtube.com/watch?v=abc123XYZ09");
        check("parseLink watch youtube", l1 != null && l1.hasVideo()
                && "abc123XYZ09".equals(l1.videoId) && !l1.hasPlaylist(),
                String.valueOf(l1));

        OmegaSearch.Link l2 = OmegaSearch.parseLink(
                "https://music.youtube.com/watch?v=abc123XYZ09&list=OLAK5uy_abc123XYZ");
        check("parseLink watch music + list", l2 != null
                && "abc123XYZ09".equals(l2.videoId)
                && "OLAK5uy_abc123XYZ".equals(l2.playlistId)
                && "VLOLAK5uy_abc123XYZ".equals(l2.browseId),
                String.valueOf(l2));

        OmegaSearch.Link l3 = OmegaSearch.parseLink(
                "mira esto https://youtu.be/abc123XYZ09?list=PLabc123XYZ09 porfa");
        check("parseLink youtu.be entre palabras + list", l3 != null
                && "abc123XYZ09".equals(l3.videoId)
                && "PLabc123XYZ09".equals(l3.playlistId),
                String.valueOf(l3));

        OmegaSearch.Link l4 = OmegaSearch.parseLink(
                "https://www.youtube.com/shorts/abc123XYZ09");
        check("parseLink shorts", l4 != null && "abc123XYZ09".equals(l4.videoId),
                String.valueOf(l4));

        OmegaSearch.Link l5 = OmegaSearch.parseLink(
                "https://www.youtube.com/live/abc123XYZ09?si=xyz");
        check("parseLink live", l5 != null && "abc123XYZ09".equals(l5.videoId),
                String.valueOf(l5));

        OmegaSearch.Link l6 = OmegaSearch.parseLink(
                "https://www.youtube.com/playlist?list=PLabc123XYZ09");
        check("parseLink playlist", l6 != null && !l6.hasVideo()
                && l6.hasPlaylist() && "VLPLabc123XYZ09".equals(l6.browseId),
                String.valueOf(l6));

        OmegaSearch.Link l7 = OmegaSearch.parseLink(
                "https://music.youtube.com/browse/MPREb_abc123XYZ09");
        check("parseLink browse MPRE (álbum)", l7 != null
                && "MPREb_abc123XYZ09".equals(l7.browseId) && !l7.hasVideo(),
                String.valueOf(l7));

        OmegaSearch.Link l8 = OmegaSearch.parseLink(
                "music.youtube.com/browse/VLPLabc123XYZ09");
        check("parseLink browse VL sin esquema", l8 != null
                && "VLPLabc123XYZ09".equals(l8.browseId)
                && "PLabc123XYZ09".equals(l8.playlistId),
                String.valueOf(l8));

        check("parseLink texto sin enlace es null",
                OmegaSearch.parseLink("mic sessions jahneration") == null
                        && OmegaSearch.parseLink(
                            "https://www.youtube.com/results?search_query=x") == null
                        && OmegaSearch.parseLink(null) == null,
                "sin enlace / resultados / null -> null");

        // ===== normalize / similarity / correctionFor =====
        check("normalize acentos y espacios",
                "mic sesion en vivo".equals(
                        OmegaSearch.normalize("  Mic   SESIÓN ¡en vivo! ")),
                OmegaSearch.normalize("  Mic   SESIÓN ¡en vivo! "));

        double simTypo = OmegaSearch.similarity(
                "mic session janheration", "Mic Sessions Jahneration");
        double simFar = OmegaSearch.similarity(
                "mic session janheration", "Jahneration");
        check("similarity typo cerca, lejos lejos",
                simTypo > 0.8 && simFar < simTypo
                        && OmegaSearch.similarity("abc", "abc") == 1.0,
                "typo=" + simTypo + ", solo artista=" + simFar);

        String corr = OmegaSearch.correctionFor("mic session janheration",
                Arrays.asList("Mic Sessions Jahneration", "Jahneration"));
        check("correctionFor caso Jahneration",
                "Mic Sessions Jahneration".equals(corr), String.valueOf(corr));

        check("correctionFor no corrige consulta exacta",
                OmegaSearch.correctionFor("Mic Sessions Jahneration",
                        Arrays.asList("Mic Sessions Jahneration", "Jahneration")) == null
                        && OmegaSearch.correctionFor("jahneration",
                        Arrays.asList("Mic Sessions Jahneration")) == null,
                "exacta y subconjunto exacto -> null");

        check("correctionFor sin candidato cercano es null",
                OmegaSearch.correctionFor("mic session janheration",
                        Arrays.asList("Radiohead Creep", "Odisseo")) == null,
                "candidatos lejanos -> null");

        // ===== artistOf / labelFor =====
        check("artistOf desde subtítulos",
                "Jahneration".equals(OmegaSearch.artistOf(item("song", "x", null,
                        "Mic Sessions", "Canción • Jahneration • 3:12")))
                        && "Jahneration".equals(OmegaSearch.artistOf(item(
                        "album", null, "MPREb_x", "Mic Sessions",
                        "Álbum • Jahneration • 2024")))
                        && "Jahneration".equals(OmegaSearch.artistOf(item(
                        "artist", null, "UCx", "Jahneration",
                        "Artista • 100 mil suscriptores"))),
                "canción/álbum/artista -> Jahneration");

        OmegaExtractor.Item liveFlag = item("video", "x", null,
                "Mic Sessions", "Video • Jahneration");
        liveFlag.live = true;
        check("labelFor en vivo (bandera y título)",
                "En vivo".equals(OmegaSearch.labelFor(liveFlag))
                        && "En vivo".equals(OmegaSearch.labelFor(item("song", "x",
                        null, "Mic Sessions (En vivo)", "Canción • Jahneration")))
                        && !"En vivo".equals(OmegaSearch.labelFor(item("song", "x",
                        null, "Live Forever", "Canción • Oasis"))),
                "live/(En vivo) sí; «Live Forever» no");

        check("labelFor remix y cover",
                "Remix".equals(OmegaSearch.labelFor(item("song", "x", null,
                        "Mic Sessions (Remix)", "Canción • Jahneration")))
                        && "Cover".equals(OmegaSearch.labelFor(item("video", "x",
                        null, "Mic Sessions (Cover)", "Video • Alguien")))
                        && "Cover".equals(OmegaSearch.labelFor(item("video", "x",
                        null, "Tributo a Jahneration", "Video • Alguien")))
                        && "Oficial".equals(OmegaSearch.labelFor(item("song", "x",
                        null, "Mic Sessions (Versión acústica)",
                        "Canción • Jahneration"))),
                "remix/cover/tributo sí; acústica de catálogo no es cover");

        check("labelFor oficial solo con señal honesta",
                "Oficial".equals(OmegaSearch.labelFor(item("video", "x", null,
                        "Mic Sessions (Official Video)", "Video • Jahneration")))
                        && "Oficial".equals(OmegaSearch.labelFor(item("video", "x",
                        null, "Mic Sessions", "Video • JahnerationVEVO")))
                        && "Oficial".equals(OmegaSearch.labelFor(item("song", "x",
                        null, "Mic Sessions", "Canción • Jahneration")))
                        && "".equals(OmegaSearch.labelFor(item("video", "x", null,
                        "Mic Sessions", "Video • UnCanalCualquiera")))
                        && "".equals(OmegaSearch.labelFor(item("album", null,
                        "MPREb_x", "Mic Sessions", "Álbum • Jahneration • 2024"))),
                "official/VEVO/catálogo sí; video sin señal y álbum no");

        // ===== rankAndDedupe =====
        OmegaExtractor.Item poorDup = item("song", "idPrincipal", null,
                "Mic Sessions", "Canción • Jahneration");
        OmegaExtractor.Item rich = item("song", "idPrincipal", null,
                "Mic Sessions", "Canción • Jahneration • 3:12");
        rich.thumb = "https://example.invalid/t.jpg";
        rich.duration = "3:12";
        OmegaExtractor.Item sameTitleArtist = item("song", "idOtro", null,
                "Mic Sessions", "Canción • Jahneration • 3:12");
        List<OmegaExtractor.Item> mixed = new ArrayList<>(Arrays.asList(
                item("song", "idOtra", null, "Otra cosa", "Canción • Otro Artista"),
                item("video", "idVideo", null, "Mic Sessions (Official Video)",
                        "Video • Jahneration"),
                poorDup,
                item("song", "idLive", null, "Mic Sessions (En vivo)",
                        "Canción • Jahneration"),
                item("album", null, "MPREb_abc", "Mic Sessions",
                        "Álbum • Jahneration • 2024"),
                rich,
                sameTitleArtist,
                item("song", "idRemix", null, "Mic Sessions (Remix)",
                        "Canción • Jahneration"),
                item("artist", null, "UCjah", "Jahneration",
                        "Artista • 100 mil suscriptores")));
        List<OmegaExtractor.Item> ranked = OmegaSearch.rankAndDedupe(
                "mic sessions jahneration", mixed);
        boolean hasLive = false, hasRemix = false, hasAlbum = false;
        int principalCount = 0;
        for (OmegaExtractor.Item it : ranked) {
            if ("idLive".equals(it.id)) hasLive = true;
            if ("idRemix".equals(it.id)) hasRemix = true;
            if ("album".equals(it.type)) hasAlbum = true;
            if ("song".equals(it.type) && "Mic Sessions".equals(it.title))
                principalCount++;
        }
        check("rankAndDedupe exacta primero",
                !ranked.isEmpty() && "song".equals(ranked.get(0).type)
                        && "Mic Sessions".equals(ranked.get(0).title),
                "primero: " + (ranked.isEmpty() ? "vacío" : ranked.get(0)));
        check("rankAndDedupe dedupe por key y título+artista, conserva el mejor",
                principalCount == 1 && ranked.get(0).thumb != null
                        && !ranked.get(0).thumb.isEmpty(),
                "principales=" + principalCount + ", total=" + ranked.size());
        check("rankAndDedupe versiones visibles y álbum no se pierde",
                hasLive && hasRemix && hasAlbum
                        && "Otra cosa".equals(ranked.get(ranked.size() - 1).title),
                "live=" + hasLive + " remix=" + hasRemix + " album=" + hasAlbum
                        + ", orden=" + ranked);

        List<OmegaExtractor.Item> exactTitle = OmegaSearch.rankAndDedupe(
                "otra cosa", mixed);
        check("rankAndDedupe título exacto manda",
                "Otra cosa".equals(exactTitle.get(0).title),
                "primero: " + exactTitle.get(0));

        // ===== signatureCipher / n-param (parser, sin fingir descifrado) =====
        Map<String, String> cipher = OmegaSearchTestCipher.parse();
        check("parseSignatureCipher decodifica s/sp/url",
                "ABC=".equals(cipher.get("s")) && "sig".equals(cipher.get("sp"))
                        && "https://example.invalid/v?n=xyz".equals(cipher.get("url")),
                cipher.toString());
        check("extractNParam detecta n y su ausencia",
                "xyz".equals(OmegaExtractor.extractNParam(
                        "https://example.invalid/v?n=xyz&expire=1"))
                        && OmegaExtractor.extractNParam(
                        "https://example.invalid/v?expire=1") == null,
                "n=xyz sí, sin n null");

        // ===== searchAll: mezcla y tolera un filtro caído =====
        OmegaExtractor exAll = new OmegaExtractor();
        exAll.setTransport((url, body, headers) -> {
            if (body.contains("EgWKAQJQ")) // filtro podcast: cae
                throw new IllegalStateException("HTTP 403");
            if (body.contains("EgWKAQII")) // canciones
                return searchJson(songRenderer("Mic Sessions",
                        "Canción • Jahneration • 3:12", "idPrincipal"));
            if (body.contains("EgWKAQIY")) // álbumes
                return searchJson(albumRenderer("Mic Sessions",
                        "Álbum • Jahneration • 2024", "MPREb_abc"));
            if (body.contains("\"params\"")) // resto de filtros: vacío
                return searchJson();
            return searchJson(songRenderer("Otra cosa",
                    "Canción • Otro Artista", "idOtra"));
        });
        OmegaExtractor.Page all = exAll.searchAll("mic sessions jahneration");
        boolean allHasAlbum = false;
        for (OmegaExtractor.Item it : all.items)
            if ("album".equals(it.type)) allHasAlbum = true;
        check("searchAll mezcla, ordena y tolera fallo parcial",
                !all.items.isEmpty() && "Mic Sessions".equals(all.items.get(0).title)
                        && "song".equals(all.items.get(0).type) && allHasAlbum
                        && !all.sections.isEmpty(),
                "items=" + all.items + ", secciones=" + all.sections.size());

        OmegaExtractor exAllFail = new OmegaExtractor();
        exAllFail.setTransport((url, body, headers) -> {
            throw new IllegalStateException("HTTP 403");
        });
        boolean propagated = false;
        try { exAllFail.searchAll("x"); }
        catch (Exception e) { propagated = true; }
        check("searchAll propaga si todo falla", propagated, "lanzó excepción");

        // ===== searchVideos: filtro real y respaldo =====
        OmegaExtractor exVid = new OmegaExtractor();
        exVid.setTransport((url, body, headers) -> body.contains("EgWKAQIQ")
                ? searchJson(songRenderer("Mic Sessions (Official Video)",
                        "Video • Jahneration • 3:12", "idVideo"))
                : searchJson());
        OmegaExtractor.Page vids = exVid.searchVideos("mic sessions");
        check("searchVideos usa filtro de video",
                vids.items.size() == 1 && "video".equals(vids.items.get(0).type),
                "items=" + vids.items);

        OmegaExtractor exVidFallback = new OmegaExtractor();
        exVidFallback.setTransport((url, body, headers) -> body.contains("\"params\"")
                ? searchJson()
                : searchJson(
                        songRenderer("Mic Sessions", "Canción • Jahneration", "idSong"),
                        songRenderer("Mic Sessions en directo",
                                "Video • Jahneration", "idVideo")));
        OmegaExtractor.Page vids2 = exVidFallback.searchVideos("mic sessions");
        check("searchVideos respaldo sin filtro si viene vacío",
                vids2.items.size() == 1 && "idVideo".equals(vids2.items.get(0).id),
                "items=" + vids2.items);

        // ===== correctionSuggestion =====
        OmegaExtractor.Page results = new OmegaExtractor.Page();
        results.items.add(item("song", "idPrincipal", null, "Mic Sessions",
                "Canción • Jahneration • 3:12"));
        OmegaExtractor exCorr = new OmegaExtractor();
        exCorr.setTransport((url, body, headers) -> {
            throw new IllegalStateException("HTTP 403"); // sugerencias caídas
        });
        String sugg = exCorr.correctionSuggestion("mic session janheration", results);
        check("correctionSuggestion sin red usa resultados",
                "Mic Sessions Jahneration".equals(sugg), String.valueOf(sugg));
        check("correctionSuggestion exacta y enlace dan null",
                exCorr.correctionSuggestion("Mic Sessions Jahneration", results) == null
                        && exCorr.correctionSuggestion(
                        "https://youtu.be/abc123XYZ09", results) == null,
                "exacta/enlace -> null");

        // ===== healthCheck: limpia enfriamiento de la ruta buena =====
        OmegaExtractor exHealth = new OmegaExtractor();
        exHealth.setTransport((url, body, headers) -> BOT);
        try {
            exHealth.resolveAudio("abc123XYZ09", OmegaExtractor.Quality.AAC,
                    null, true);
        } catch (Exception ignored) { }
        boolean cooledBefore = exHealth.knownBadClients().contains("VISIONOS");
        exHealth.setTransport((url, body, headers) ->
                body.contains("\"clientName\":\"VISIONOS\"") ? AUDIO_OK : BOT);
        List<String> health = exHealth.healthCheck("abc123XYZ09");
        String healthText = String.join("\n", health);
        check("healthCheck OK, limpia enfriamiento y resume",
                cooledBefore
                        && healthText.contains("VISIONOS: OK")
                        && healthText.contains("131 kbps")
                        && healthText.contains("enfriamiento limpio")
                        && healthText.contains("Rutas buenas ahora: VISIONOS")
                        && !exHealth.knownBadClients().contains("VISIONOS"),
                healthText.replace("\n", " | "));

        // ===== diagnóstico honesto de cifrado =====
        OmegaExtractor exCipher = new OmegaExtractor();
        String applied = exCipher.applyClientConfig("{\"version\":2,\"clients\":["
                + "{\"name\":\"VISIONOS\",\"version\":\"1.02\","
                + "\"ua\":\"com.apple.visionos.youtube/1.02\",\"clientId\":\"101\"},"
                + "{\"name\":\"WEB\",\"version\":\"2.20241202.01.00\","
                + "\"ua\":\"Mozilla/5.0 (Windows NT 10.0) Chrome/131\","
                + "\"clientId\":\"1\"}]}");
        exCipher.setTransport((url, body, headers) -> CIPHERED);
        List<String> cipherHealth = exCipher.healthCheck("abc123XYZ09");
        String cipherText = String.join("\n", cipherHealth);
        check("signatureCipher se reporta «requiere descifrado»",
                applied.startsWith("Config aplicada")
                        && cipherText.contains("requiere descifrado")
                        && cipherText.contains("ninguna entregó audio"),
                cipherText.replace("\n", " | "));

        // ===== applyClientConfig estricta =====
        OmegaExtractor exCfg = new OmegaExtractor();
        String noGood = exCfg.applyClientConfig("{\"version\":2,\"clients\":["
                + "{\"name\":\"WEB\",\"version\":\"2.20241202.01.00\","
                + "\"ua\":\"Mozilla/5.0 (Windows NT 10.0) Chrome/131\","
                + "\"clientId\":\"1\"}]}");
        check("config que quita rutas buenas se rechaza",
                noGood.contains("rechazada") && noGood.contains("rutas buenas"),
                noGood);

        String badName = exCfg.applyClientConfig("{\"version\":2,\"clients\":["
                + "{\"name\":\"visionos\",\"version\":\"1.02\","
                + "\"ua\":\"com.apple.visionos.youtube/1.02\",\"clientId\":\"101\"}]}");
        String badKey = exCfg.applyClientConfig("{\"version\":2,\"clients\":["
                + "{\"name\":\"VISIONOS\",\"version\":\"1.02\","
                + "\"ua\":\"com.apple.visionos.youtube/1.02\",\"clientId\":\"101\","
                + "\"key\":\"abc&inyeccion=1\"}]}");
        String badExtra = exCfg.applyClientConfig("{\"version\":2,\"clients\":["
                + "{\"name\":\"VISIONOS\",\"version\":\"1.02\","
                + "\"ua\":\"com.apple.visionos.youtube/1.02\",\"clientId\":\"101\","
                + "\"extra\":{\"clientName\":\"WEB\"}}]}");
        String oldVersion = exCfg.applyClientConfig(
                "{\"version\":1,\"clients\":[]}");
        check("config estricta: nombre/clave/extra/versión",
                badName.contains("rechazada") && badKey.contains("rechazada")
                        && badExtra.contains("rechazada")
                        && oldVersion.contains("rechazada")
                        && exCfg.configVersion() == 1,
                badName + " // " + badKey + " // " + badExtra);

        String goodCfg = exCfg.applyClientConfig("{\"version\":2,"
                + "\"webRemixVersion\":\"1.20250101.01.00\",\"clients\":["
                + "{\"name\":\"VISIONOS\",\"version\":\"1.02\","
                + "\"ua\":\"com.apple.visionos.youtube/1.02\",\"clientId\":\"101\"},"
                + "{\"name\":\"ANDROID\",\"version\":\"20.11.1\","
                + "\"ua\":\"com.google.android.youtube/20.11.1 (Linux; U; Android 11) gzip\","
                + "\"clientId\":\"3\",\"extra\":{\"androidSdkVersion\":30}}]}");
        check("config válida se aplica",
                goodCfg.startsWith("Config aplicada") && exCfg.configVersion() == 2,
                goodCfg);

        System.out.println("RESUMEN OMEGASEARCH 0.5: " + pass + " PASS, "
                + fail + " FAIL");
        if (fail > 0) System.exit(1);
    }

    /** Ayudante para no repetir la cadena del cipher en el check. */
    static final class OmegaSearchTestCipher {
        static Map<String, String> parse() {
            return OmegaExtractor.parseSignatureCipher(
                    "s=ABC%3D&sp=sig&url=https%3A%2F%2Fexample.invalid%2Fv%3Fn%3Dxyz");
        }
    }
}
