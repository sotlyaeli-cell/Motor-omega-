import com.arias.extractoromega.*;
import com.sun.net.httpserver.HttpServer;
import java.io.*; import java.net.*; import java.nio.file.*; import java.util.*;

public class OmegaFixesTest {
    static int pass, fail;
    static void check(String n, boolean ok) { System.out.println((ok ? "PASS " : "FAIL ") + n); if (ok) pass++; else fail++; }
    static OmegaExtractor mk(final String[] st) {
        OmegaExtractor e = new OmegaExtractor();
        e.setStateStore(new OmegaExtractor.StateStore() {
            public String load() { return st[0]; }
            public void save(String x) { st[0] = x; }
        });
        return e;
    }
    public static void main(String[] args) throws Exception {
        // 1. cola sin red
        OmegaQueue q = new OmegaQueue();
        List<OmegaExtractor.Item> l = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            OmegaExtractor.Item it = new OmegaExtractor.Item();
            it.type = "song"; it.id = "vid0000000" + i; it.title = "t" + i; l.add(it);
        }
        q.setQueue(l, 0);
        OmegaQueue.Next n = q.nextPlayable(it -> { throw new UnknownHostException("sin red"); });
        check("cola: sin red no salta", n == null && q.stoppedByNetwork() && q.skipped.isEmpty() && q.index() == -1);
        n = q.nextPlayable(it -> { OmegaExtractor.Audio a = new OmegaExtractor.Audio(); a.url = "x"; return a; });
        check("cola: al volver la red sigue en la misma", n != null && n.item.id.equals("vid00000000"));

        // 3. config tras reiniciar
        String[] st = { null };
        mk(st).applyClientConfig("{\"version\":2,\"clients\":[{\"name\":\"ANDROID\",\"version\":\"99.1\",\"ua\":\"com.test/99.1 (Android)\",\"clientId\":\"3\"}]}");
        OmegaExtractor b = mk(st);
        check("config: versión y clientes sobreviven", b.configVersion() == 2 && b.exportState().contains("99.1"));

        // 2. reanudación
        byte[] file = new byte[3000]; Arrays.fill(file, (byte) 'B');
        HttpServer h = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        h.createContext("/", x -> {
            int f = Integer.parseInt(x.getRequestHeaders().getFirst("Range").substring(6).split("-")[0]);
            x.getResponseHeaders().add("Content-Range", "bytes " + f + "-2999/3000");
            x.sendResponseHeaders(206, 3000 - f); x.getResponseBody().write(file, f, 3000 - f); x.close();
        });
        h.start();
        String url = "http://127.0.0.1:" + h.getAddress().getPort() + "/v?id=videoA&itag=140&clen=3000";
        File dir = Files.createTempDirectory("omega").toFile(), dest = new File(dir, "s.m4a");
        byte[] stale = new byte[1000]; Arrays.fill(stale, (byte) 'A');
        Files.write(new File(dir, "s.m4a.part").toPath(), stale);
        OmegaDownloader.download(url, dest, 0, null);
        check("descarga: .part sin identidad se reinicia", Arrays.equals(Files.readAllBytes(dest.toPath()), file));
        dest.delete();
        Files.write(new File(dir, "s.m4a.part").toPath(), stale);
        Files.write(new File(dir, "s.m4a.part.meta").toPath(), "id=videoA&itag=251&clen=9999&\n9999\n".getBytes());
        OmegaDownloader.download(url, dest, 0, null);
        check("descarga: .part de otro formato se reinicia", Arrays.equals(Files.readAllBytes(dest.toPath()), file));
        dest.delete();
        Files.write(new File(dir, "s.m4a.part").toPath(), Arrays.copyOf(file, 1000));
        Files.write(new File(dir, "s.m4a.part.meta").toPath(), "id=videoB&itag=140&clen=3000&\n3000\n".getBytes());
        OmegaDownloader.download(url, dest, 0, null);
        check("descarga: .part de otra canción mismo formato se reinicia", Arrays.equals(Files.readAllBytes(dest.toPath()), file));
        dest.delete();
        Files.write(new File(dir, "s.m4a.part").toPath(), Arrays.copyOf(file, 1000));
        Files.write(new File(dir, "s.m4a.part.meta").toPath(), "id=videoA&itag=140&clen=3000&\n3000\n".getBytes());
        OmegaDownloader.Result r = OmegaDownloader.download(url + "&expire=2", dest, 0, null);
        check("descarga: mismo formato con URL renovada reanuda", r.resumed && r.complete && dest.length() == 3000);
        h.stop(0);

        // 4. un timeout no cancela el respaldo
        final int[] calls = { 0 };
        OmegaExtractor x = new OmegaExtractor();
        x.setTransport((u, body, headers) -> { calls[0]++; throw new SocketTimeoutException("timeout"); });
        try { x.resolveAudio("dQw4w9WgXcQ", (OmegaExtractor.Diag) null); check("red caída: lanza", false); }
        catch (OmegaExtractor.AudioResolveException e) {
            check("timeouts: prueba 2 rutas y reporta red (" + e.attempts.size() + ")", e.networkFailure && e.attempts.size() >= 2);
        }
        System.out.println("RESUMEN FIXES: " + pass + " PASS, " + fail + " FAIL");
    }
}
