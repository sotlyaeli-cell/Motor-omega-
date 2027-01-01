import com.arias.extractoromega.OmegaDownloader;
import com.arias.extractoromega.OmegaExtractor;
import com.arias.extractoromega.OmegaLibrary;
import com.arias.extractoromega.OmegaQueue;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pruebas JVM de OmegaLibrary (favoritos/listas/búsquedas/posiciones/
 * respaldo/persistencia), OmegaQueue editable y OmegaDownloader
 * (colección, cancelación, espacio) con servidor HTTP local.
 * Sin red externa. Salida PASS/FAIL por caso; exit 1 si algo falla.
 */
public class OmegaLibraryTest {
    static int pass = 0, fail = 0;

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + " — " + detail);
        if (ok) pass++; else fail++;
    }

    static OmegaExtractor.Item item(String type, String id, String title) {
        OmegaExtractor.Item it = new OmegaExtractor.Item();
        it.type = type;
        it.id = id;
        it.title = title;
        it.subtitle = "Artista " + id + " • Álbum";
        it.duration = "3:00";
        it.thumb = "https://img/" + id + ".jpg";
        return it;
    }

    static List<String> ids(List<OmegaExtractor.Item> items) {
        List<String> out = new ArrayList<>();
        for (OmegaExtractor.Item it : items) out.add(it.id);
        return out;
    }

    public static void main(String[] args) throws Exception {
        // Nada de proxy para el servidor local de pruebas; IPv4 para que
        // 127.0.0.1 responda igual en cualquier entorno.
        System.setProperty("java.net.preferIPv4Stack", "true");
        System.clearProperty("http.proxyHost");
        System.clearProperty("https.proxyHost");
        System.setProperty("http.nonProxyHosts", "127.0.0.1|localhost");

        testFavorites();
        testPlaylists();
        testSearches();
        testPositions();
        testSerializeRestore();
        testLegacyRestore();
        testBackup();
        testQueue();
        testDirSpace();
        testCollectionDownload();

        System.out.println("RESULTADO: " + pass + " PASS, " + fail + " FAIL");
        System.exit(fail == 0 ? 0 : 1);
    }

    static void testFavorites() {
        OmegaLibrary lib = new OmegaLibrary();
        OmegaExtractor.Item a = item("song", "a1", "Canción A");
        OmegaExtractor.Item v = item("video", "v1", "Video V");
        check("favoritos: marcar", lib.toggleFavorite(a) && lib.isFavorite("a1")
                && lib.favoriteCount() == 1, "count=" + lib.favoriteCount());
        check("favoritos: video conserva type", lib.toggleFavorite(v)
                && "video".equals(lib.favorites().get(0).type)
                && ids(lib.favorites()).equals(Arrays.asList("v1", "a1")),
                ids(lib.favorites()).toString());
        check("favoritos: desmarcar", !lib.toggleFavorite(a) && !lib.isFavorite("a1")
                && lib.favoriteCount() == 1, "count=" + lib.favoriteCount());
        check("favoritos: item inválido", !lib.toggleFavorite(null)
                && !lib.toggleFavorite(item("song", "", "Sin id"))
                && !lib.isFavorite(null), "sin cambios");
    }

    static void testPlaylists() {
        OmegaLibrary lib = new OmegaLibrary();
        OmegaLibrary.Playlist p = lib.createPlaylist("  Para correr  ");
        check("listas: crear", p.id != null && "Para correr".equals(p.name)
                && lib.playlists().size() == 1, p.id + " / " + p.name);
        check("listas: agregar", lib.addToPlaylist(p.id, item("song", "s1", "Uno"))
                && lib.addToPlaylist(p.id, item("video", "s2", "Dos"))
                && lib.playlist(p.id).items.size() == 2, ids(lib.playlist(p.id).items).toString());
        check("listas: sin duplicados", !lib.addToPlaylist(p.id, item("song", "s1", "Uno bis"))
                && lib.playlist(p.id).items.size() == 2, "sigue en 2");
        check("listas: lista inexistente", !lib.addToPlaylist("nope", item("song", "s3", "Tres"))
                && lib.playlist("nope") == null, "false/null");
        check("listas: quitar canción", lib.removeFromPlaylist(p.id, "s1")
                && !lib.removeFromPlaylist(p.id, "s1")
                && ids(lib.playlist(p.id).items).equals(Arrays.asList("s2")),
                ids(lib.playlist(p.id).items).toString());
        check("listas: renombrar", lib.renamePlaylist(p.id, "Gym")
                && "Gym".equals(lib.playlist(p.id).name)
                && !lib.renamePlaylist(p.id, "   ")
                && !lib.renamePlaylist("nope", "X"), lib.playlist(p.id).name);
        OmegaLibrary.Playlist q = lib.createPlaylist("");
        check("listas: nombre vacío e ids únicos", "Lista sin nombre".equals(q.name)
                && !q.id.equals(p.id) && lib.playlists().size() == 2, q.name);
        check("listas: borrar", lib.deletePlaylist(p.id) && !lib.deletePlaylist(p.id)
                && lib.playlists().size() == 1, "queda 1");
    }

    static void testSearches() {
        OmegaLibrary lib = new OmegaLibrary();
        lib.recordSearch("rock");
        lib.recordSearch("  jazz  ");
        lib.recordSearch("ROCK"); // duplicada sin importar mayúsculas: sube al frente
        lib.recordSearch("   ");
        lib.recordSearch(null);
        check("búsquedas: orden y duplicados",
                lib.recentSearches().equals(Arrays.asList("ROCK", "jazz")),
                lib.recentSearches().toString());
        for (int i = 0; i < 25; i++) lib.recordSearch("q" + i);
        check("búsquedas: máximo 20", lib.recentSearches().size() == 20
                && "q24".equals(lib.recentSearches().get(0))
                && "q5".equals(lib.recentSearches().get(19)),
                lib.recentSearches().toString());
        lib.clearRecentSearches();
        check("búsquedas: limpiar", lib.recentSearches().isEmpty(), "vacías");
    }

    static void testPositions() {
        OmegaLibrary lib = new OmegaLibrary();
        lib.savePosition("s1", 60_000, 180_000);
        check("posición: guardar", lib.positionFor("s1") == 60_000, "" + lib.positionFor("s1"));
        lib.savePosition("s1", 4_999, 180_000); // <5 s: borra
        check("posición: <5s borra", lib.positionFor("s1") == 0, "" + lib.positionFor("s1"));
        lib.savePosition("s1", 5_000, 180_000); // justo 5 s: guarda
        check("posición: 5s guarda", lib.positionFor("s1") == 5_000, "" + lib.positionFor("s1"));
        lib.savePosition("s1", 95_000, 100_000); // justo 95%: guarda
        check("posición: 95% guarda", lib.positionFor("s1") == 95_000, "" + lib.positionFor("s1"));
        lib.savePosition("s1", 95_001, 100_000); // >95%: borra (ya casi terminó)
        check("posición: >95% borra", lib.positionFor("s1") == 0, "" + lib.positionFor("s1"));
        lib.savePosition("s2", 30_000, 0); // duración desconocida: guarda
        lib.clearPosition("s2");
        check("posición: limpiar y desconocida", lib.positionFor("s2") == 0
                && lib.positionFor("nunca") == 0 && lib.positionFor(null) == 0, "0");
    }

    /** Biblioteca con de todo, para serialize/backup. */
    static OmegaLibrary fullLibrary() {
        OmegaLibrary lib = new OmegaLibrary();
        lib.record(item("song", "h1", "Historial Uno"));
        lib.record(item("song", "h2", "Historial\tDos\ncon saltos"));
        lib.record(item("song", "h1", "Historial Uno")); // plays=2
        OmegaExtractor.Item fav = item("video", "f1", "Favorito \"con comillas\" \\ y barra");
        fav.explicit = true;
        lib.toggleFavorite(fav);
        lib.toggleFavorite(item("song", "f2", "Otro favorito"));
        OmegaLibrary.Playlist p = lib.createPlaylist("Mi lista\tcon tab");
        lib.addToPlaylist(p.id, item("song", "p1", "En lista 1"));
        lib.addToPlaylist(p.id, item("video", "p2", "En lista 2"));
        lib.createPlaylist("Vacía");
        lib.recordSearch("primera");
        lib.recordSearch("segunda");
        lib.savePosition("p1", 42_000, 200_000);
        lib.putSetting("calidad", "opus");
        lib.putSetting("volumen", "80");
        return lib;
    }

    static void checkFull(String prefix, OmegaLibrary lib, String playlistId) {
        OmegaLibrary.Entry h1 = null;
        for (OmegaLibrary.Entry e : lib.history()) if (e.id.equals("h1")) h1 = e;
        check(prefix + ": historial", lib.size() == 2 && h1 != null && h1.plays == 2,
                lib.size() + " entradas");
        check(prefix + ": favoritos", ids(lib.favorites()).equals(Arrays.asList("f2", "f1"))
                && "video".equals(lib.favorites().get(1).type)
                && lib.favorites().get(1).explicit
                && lib.favorites().get(1).title.contains("comillas"),
                ids(lib.favorites()).toString());
        OmegaLibrary.Playlist p = lib.playlist(playlistId);
        check(prefix + ": listas", lib.playlists().size() == 2 && p != null
                && ids(p.items).equals(Arrays.asList("p1", "p2"))
                && "video".equals(p.items.get(1).type),
                lib.playlists().size() + " listas");
        check(prefix + ": búsquedas", lib.recentSearches().equals(Arrays.asList("segunda", "primera")),
                lib.recentSearches().toString());
        check(prefix + ": posición y ajustes", lib.positionFor("p1") == 42_000
                && "opus".equals(lib.setting("calidad", "?"))
                && "80".equals(lib.setting("volumen", "?"))
                && "def".equals(lib.setting("nope", "def")), "ok");
    }

    static void testSerializeRestore() {
        OmegaLibrary lib = fullLibrary();
        String playlistId = lib.playlists().get(0).id;
        String data = lib.serialize();
        check("serialize: cabecera v2", data.startsWith("OMEGA-LIBRARY\t2\n"),
                data.substring(0, Math.min(20, data.length())).replace("\t", "<tab>"));
        OmegaLibrary restored = new OmegaLibrary();
        restored.restore(data);
        checkFull("serialize/restore", restored, playlistId);
        String h2Title = "";
        for (OmegaLibrary.Entry e : restored.history())
            if (e.id.equals("h2")) h2Title = e.title;
        check("serialize/restore: título con tab/salto escapado",
                h2Title.equals("Historial\tDos\ncon saltos"),
                h2Title.replace("\t", "<tab>").replace("\n", "<nl>"));
        check("serialize/restore: ida y vuelta estable",
                restored.serialize().equals(data), "mismo texto");
        restored.restore(null);
        check("restore null: todo vacío", restored.size() == 0 && restored.favoriteCount() == 0
                && restored.playlists().isEmpty() && restored.recentSearches().isEmpty(),
                "vacío");
    }

    static void testLegacyRestore() {
        // Formato viejo exacto: id, título, subtítulo, portada, playedAt, plays.
        String legacy = "viejo1\tCanción Vieja\tArtista X • Álbum\thttps://img/1.jpg\t1700000000000\t7\n"
                + "viejo2\tOtra\tArtista Y\thttps://img/2.jpg\t1700000001000\t3\n"
                + "línea dañada sin tabs\n";
        OmegaLibrary lib = new OmegaLibrary();
        lib.toggleFavorite(item("song", "previo", "Previo"));
        lib.restore(legacy);
        check("formato viejo: historial leído", lib.size() == 2
                && lib.history().get(0).id.equals("viejo2")
                && lib.history().get(1).plays == 7
                && lib.history().get(1).playedAt == 1700000000000L,
                lib.size() + " entradas");
        check("formato viejo: resto vacío", lib.favoriteCount() == 0
                && lib.playlists().isEmpty() && lib.recentSearches().isEmpty()
                && lib.topArtists(5).contains("Artista X"), lib.topArtists(5).toString());
        // Y al guardar de nuevo ya sale en formato nuevo sin perder el historial.
        OmegaLibrary again = new OmegaLibrary();
        again.restore(lib.serialize());
        check("formato viejo -> nuevo", again.size() == 2
                && again.history().get(1).id.equals("viejo1"), "conservado");
    }

    static void testBackup() {
        OmegaLibrary lib = fullLibrary();
        String playlistId = lib.playlists().get(0).id;
        String json = lib.exportBackup();
        check("backup: JSON versionado", json.contains("\"format\": \"extractoromega-backup\"")
                && json.contains("\"version\": 1"), "cabecera ok");

        OmegaLibrary imported = new OmegaLibrary();
        imported.toggleFavorite(item("song", "basura", "Se reemplaza"));
        String msg = imported.importBackup(json);
        check("backup: mensaje con conteos", msg.contains("2 favoritos")
                && msg.contains("2 listas (2 canciones)") && msg.contains("2 del historial")
                && msg.contains("2 búsquedas") && msg.contains("1 posiciones")
                && msg.contains("2 ajustes"), msg);
        checkFull("backup ida-y-vuelta", imported, playlistId);
        check("backup: reemplaza lo anterior", !imported.isFavorite("basura"), "sin basura");

        String[] invalid = {
                null, "", "no es json", "{}", "{\"format\":\"otro\",\"version\":1}",
                "{\"format\":\"extractoromega-backup\",\"version\":99}",
                "{\"format\":\"extractoromega-backup\"}",
                "{\"format\":\"extractoromega-backup\",\"version\":1,\"favorites\":{}}",
                "{\"format\":\"extractoromega-backup\",\"version\":1,\"favorites\":[{\"title\":\"sin id\"}]}",
                json.substring(0, json.length() / 2), // truncado
        };
        boolean allThrew = true;
        String firstMsg = "";
        for (String bad : invalid) {
            try {
                imported.importBackup(bad);
                allThrew = false;
                firstMsg = "no lanzó para: " + bad;
            } catch (IllegalArgumentException e) {
                if (firstMsg.isEmpty()) firstMsg = e.getMessage();
            }
        }
        check("backup inválido: lanza IllegalArgumentException", allThrew, firstMsg);
        checkFull("backup inválido no destruye", imported, playlistId);
    }

    static void testQueue() {
        OmegaQueue q = new OmegaQueue();
        q.setQueue(Arrays.asList(item("song", "a", "A"), item("song", "b", "B"),
                item("song", "c", "C"), item("song", "d", "D")), 1);
        check("cola: actual inicial", q.index() == 0 && q.current().id.equals("a"),
                "index=" + q.index());
        check("cola: insertNext", q.insertNext(item("song", "x", "X"))
                && ids(q.items()).equals(Arrays.asList("a", "x", "b", "c", "d"))
                && q.current().id.equals("a"), ids(q.items()).toString());
        check("cola: insertNext duplicada", !q.insertNext(item("song", "b", "B bis"))
                && q.size() == 5, "size=" + q.size());
        check("cola: append y duplicada", q.append(item("song", "e", "E"))
                && !q.append(item("song", "e", "E bis"))
                && ids(q.items()).equals(Arrays.asList("a", "x", "b", "c", "d", "e")),
                ids(q.items()).toString());
        // Mover una posterior cruzando la actual: la actual sigue siendo "a".
        check("cola: move cruzando actual", q.move(5, 0)
                && ids(q.items()).equals(Arrays.asList("e", "a", "x", "b", "c", "d"))
                && q.current().id.equals("a") && q.index() == 1,
                ids(q.items()) + " index=" + q.index());
        // Mover la actual: el índice la sigue.
        check("cola: move la actual", q.move(1, 3)
                && ids(q.items()).equals(Arrays.asList("e", "x", "b", "a", "c", "d"))
                && q.current().id.equals("a") && q.index() == 3,
                ids(q.items()) + " index=" + q.index());
        check("cola: move fuera de rango", !q.move(-1, 0) && !q.move(0, 99)
                && q.move(2, 2), "sin cambios");
        // Quitar una anterior: la actual no cambia.
        OmegaExtractor.Item removed = q.removeAt(0);
        check("cola: removeAt anterior", removed.id.equals("e")
                && q.current().id.equals("a") && q.index() == 2,
                ids(q.items()) + " index=" + q.index());
        // Quitar la actual: nextPlayable debe avanzar a la que seguía ("c").
        removed = q.removeAt(q.index());
        OmegaQueue.Next next = q.nextPlayable(it -> {
            OmegaExtractor.Audio audio = new OmegaExtractor.Audio();
            audio.url = "http://local/" + it.id;
            return audio;
        });
        check("cola: removeAt actual y siguiente", removed.id.equals("a") && next != null
                && next.item.id.equals("c") && q.current().id.equals("c"),
                ids(q.items()) + " index=" + q.index());
        check("cola: removeAt fuera de rango y re-agregar",
                q.removeAt(99) == null && q.append(item("song", "a", "A otra vez")),
                ids(q.items()).toString());
    }

    static void writeFile(File f, int bytes) throws Exception {
        f.getParentFile().mkdirs();
        try (OutputStream out = new FileOutputStream(f)) {
            byte[] buf = new byte[bytes];
            Arrays.fill(buf, (byte) 7);
            out.write(buf);
        }
    }

    static void testDirSpace() throws Exception {
        File dir = Files.createTempDirectory("omega-dir-test").toFile();
        try {
            writeFile(new File(dir, "a.m4a"), 1000);
            writeFile(new File(dir, "a.m4a.json"), 100);
            writeFile(new File(dir, "b.m4a.part"), 500);
            writeFile(new File(dir, "sub/c.m4a"), 2000);
            writeFile(new File(dir, "sub/d.m4a.part"), 300);
            check("dirSize: recursivo", OmegaDownloader.dirSize(dir) == 3900,
                    OmegaDownloader.dirSize(dir) + " bytes");
            check("dirSize: inexistente/null", OmegaDownloader.dirSize(new File(dir, "nope")) == 0
                    && OmegaDownloader.dirSize(null) == 0, "0");
            int deleted = OmegaDownloader.clearDir(dir, true);
            check("clearDir keepPartials", deleted == 3
                    && new File(dir, "b.m4a.part").exists()
                    && new File(dir, "sub/d.m4a.part").exists()
                    && !new File(dir, "a.m4a").exists()
                    && OmegaDownloader.dirSize(dir) == 800,
                    "borrados=" + deleted + " quedan=" + OmegaDownloader.dirSize(dir));
            deleted = OmegaDownloader.clearDir(dir, false);
            check("clearDir todo", deleted == 2 && OmegaDownloader.dirSize(dir) == 0
                    && dir.exists() && !new File(dir, "sub").exists(),
                    "borrados=" + deleted);
            check("clearDir inválido", OmegaDownloader.clearDir(null, false) == 0
                    && OmegaDownloader.clearDir(new File(dir, "nope"), false) == 0, "0");
        } finally {
            OmegaDownloader.clearDir(dir, false);
            dir.delete();
        }
    }

    // ---------- colección con servidor local (rangos como googlevideo) ----------

    static byte[] pattern(int size, int seed) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) data[i] = (byte) ((i * 31 + seed) % 251);
        return data;
    }

    static HttpHandler rangeHandler(final byte[] data) {
        return new HttpHandler() {
            public void handle(HttpExchange ex) throws java.io.IOException {
                String range = ex.getRequestHeaders().getFirst("Range");
                int start = 0, end = data.length - 1;
                if (range != null && range.startsWith("bytes=")) {
                    String[] parts = range.substring(6).split("-", -1);
                    start = Integer.parseInt(parts[0]);
                    if (parts.length > 1 && !parts[1].isEmpty())
                        end = Math.min(end, Integer.parseInt(parts[1]));
                }
                if (start >= data.length) {
                    ex.getResponseHeaders().set("Content-Range", "bytes */" + data.length);
                    ex.sendResponseHeaders(416, -1);
                    ex.close();
                    return;
                }
                int len = end - start + 1;
                ex.getResponseHeaders().set("Content-Range",
                        "bytes " + start + "-" + end + "/" + data.length);
                ex.sendResponseHeaders(206, len);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(data, start, len);
                }
                ex.close();
            }
        };
    }

    static byte[] readAll(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] data = new byte[(int) f.length()];
            int read = 0, n;
            while ((n = in.read(data, read, data.length - read)) > 0) read += n;
            return data;
        }
    }

    static void testCollectionDownload() throws Exception {
        final byte[] dataA = pattern(1_500_000, 3);   // 2 trozos de rango
        final byte[] dataB = pattern(400_000, 9);
        final byte[] dataBig = pattern(2_500_000, 5); // para cancelar a mitad
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a", rangeHandler(dataA));
        server.createContext("/b", rangeHandler(dataB));
        server.createContext("/big", rangeHandler(dataBig));
        server.createContext("/fail", new HttpHandler() {
            public void handle(HttpExchange ex) throws java.io.IOException {
                ex.sendResponseHeaders(500, -1);
                ex.close();
            }
        });
        server.start();
        File dir = Files.createTempDirectory("omega-dl-test").toFile();
        try {
            final String base = "http://127.0.0.1:" + server.getAddress().getPort();
            OmegaDownloader.UrlResolver resolver = new OmegaDownloader.UrlResolver() {
                public OmegaDownloader.AudioUrl resolve(OmegaExtractor.Item it) {
                    String path = it.id.equals("bad") ? "/fail" : "/" + it.id;
                    return new OmegaDownloader.AudioUrl(base + path, "TestUA", "audio/mp4", 128000);
                }
            };
            List<OmegaExtractor.Item> items = Arrays.asList(
                    item("song", "a", "Tema A"), item("song", "bad", "Tema Malo"),
                    item("song", "b", "Tema B"));
            for (OmegaExtractor.Item it : items) it.thumb = ""; // sin portada en el test
            final List<String> progressLog = new ArrayList<>();
            OmegaDownloader.CollectionResult r = OmegaDownloader.downloadCollection(
                    items, dir, resolver,
                    (index, total, it, done, totalBytes) ->
                            progressLog.add(index + "/" + total + " " + it.id + " " + done + "/" + totalBytes),
                    null);
            check("colección: 2 ok + 1 fallo sin detenerse", r.ok == 2 && r.failed == 1
                    && !r.cancelled && r.errors.size() == 1
                    && r.errors.get(0).contains("Tema Malo"), r.errors.toString());
            File fileA = new File(dir, OmegaDownloader.fileNameFor(items.get(0), "audio/mp4"));
            File fileB = new File(dir, OmegaDownloader.fileNameFor(items.get(2), "audio/mp4"));
            check("colección: contenido íntegro y metadata",
                    Arrays.equals(readAll(fileA), dataA) && Arrays.equals(readAll(fileB), dataB)
                    && OmegaDownloader.readMetadata(fileA) != null
                    && "a".equals(OmegaDownloader.readMetadata(fileA).id),
                    fileA.length() + "+" + fileB.length() + " bytes");
            check("colección: progreso reportado", progressLog.contains("0/3 a 1500000/1500000")
                    && progressLog.contains("2/3 b 400000/400000"),
                    progressLog.toString());

            // Cancelación a mitad de una canción grande: deja .part reanudable.
            OmegaExtractor.Item big = item("song", "big", "Tema Grande");
            big.thumb = "";
            final OmegaDownloader.SimpleCancelToken token = new OmegaDownloader.SimpleCancelToken();
            OmegaDownloader.CollectionResult rc = OmegaDownloader.downloadCollection(
                    Arrays.asList(big, item("song", "b", "Tema B2")), dir, resolver,
                    (index, total, it, done, totalBytes) -> {
                        if (index == 0 && done >= 1_000_000) token.cancel();
                    }, token);
            File destBig = new File(dir, OmegaDownloader.fileNameFor(big, "audio/mp4"));
            File partBig = new File(dir, destBig.getName() + ".part");
            check("colección: cancelación limpia", rc.cancelled && rc.ok == 0 && rc.failed == 0
                    && partBig.exists() && partBig.length() == 1_000_000 && !destBig.exists(),
                    "part=" + (partBig.exists() ? partBig.length() : -1));

            // Reanudar ese .part sin token completa con el contenido exacto.
            OmegaDownloader.Result resumed = OmegaDownloader.download(
                    base + "/big", destBig, 0, null, "TestUA", null);
            check("descarga: reanuda tras cancelar", resumed.complete && resumed.resumed
                    && !resumed.cancelled && Arrays.equals(readAll(destBig), dataBig),
                    resumed.bytes + " bytes");

            // Token ya cancelado: ni toca la red ni borra el .part existente.
            writeFile(new File(dir, "x.m4a.part"), 123);
            OmegaDownloader.SimpleCancelToken pre = new OmegaDownloader.SimpleCancelToken();
            pre.cancel();
            OmegaDownloader.Result rp = OmegaDownloader.download(
                    base + "/a", new File(dir, "x.m4a"), 0, null, pre);
            check("descarga: token precancelado", rp.cancelled && !rp.complete
                    && rp.bytes == 123 && new File(dir, "x.m4a.part").length() == 123,
                    "bytes=" + rp.bytes);
        } finally {
            server.stop(0);
            OmegaDownloader.clearDir(dir, false);
            dir.delete();
        }
    }
}
