import com.arias.extractoromega.OmegaExtractor;
import com.arias.extractoromega.OmegaMotor;
import com.arias.sonavia.SonaviaLogic;

import java.util.ArrayList;
import java.util.List;

/** Pruebas sin red de Sonavia 0.2: logica pura + orden del motor. */
public final class SonaviaLogicTest {
    static int pass, fail;
    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("PASS " + name); }
        else { fail++; System.out.println("FAIL " + name); }
    }

    public static void main(String[] args) {
        check("rama principal HLS", SonaviaLogic.branchLabel(
                OmegaMotor.Branch.HLS_IOS_PRODUCER)
                .contains("principal"));
        check("rama cazador respaldo", SonaviaLogic.branchLabel(
                OmegaMotor.Branch.WEB_REMIX_CAZADOR)
                .contains("respaldo"));
        check("formato ms", "1:42".equals(SonaviaLogic.formatMs(102_000)));
        check("formato ms cero", "0:00".equals(SonaviaLogic.formatMs(-5)));
        check("formato MB", SonaviaLogic.formatBytes(4_261_429)
                .endsWith("MB"));
        check("cache segura", "abc-123_X.audio".equals(
                SonaviaLogic.cacheName("abc-123/X")));
        check("enlace youtube", SonaviaLogic.isYouTubeLink(
                "https://music.youtube.com/watch?v=abc123XYZ"));
        check("id de enlace", "abc123XYZ".equals(
                SonaviaLogic.extractVideoId(
                        "https://www.youtube.com/watch?v=abc123XYZ&x=1")));
        check("id corto", "abc123XYZ".equals(
                SonaviaLogic.extractVideoId("https://youtu.be/abc123XYZ")));
        check("sin id", SonaviaLogic.extractVideoId("hola") == null);

        OmegaMotor motor = new OmegaMotor();
        List<OmegaMotor.Branch> order = motor.branchOrder();
        check("principal HLS primero",
                order.get(0) == OmegaMotor.Branch.HLS_IOS_PRODUCER);
        check("segunda clasica IOS_PRODUCER",
                order.get(1) == OmegaMotor.Branch.CLASSIC_IOS_PRODUCER);
        check("cazador al final",
                order.get(order.size() - 1)
                        == OmegaMotor.Branch.WEB_REMIX_CAZADOR);
        check("peso principal mayor",
                motor.branchWeight(OmegaMotor.Branch.HLS_IOS_PRODUCER)
                        > motor.branchWeight(
                        OmegaMotor.Branch.CLASSIC_IOS_PRODUCER));

        // Bug busqueda 0.1: "" y plurales volvian vacios siempre.
        check("filtro vacio es Todo",
                OmegaMotor.normalizeSearchFilter("") == null);
        check("filtro all es Todo",
                OmegaMotor.normalizeSearchFilter("all") == null);
        check("filtro songs a song",
                "song".equals(OmegaMotor.normalizeSearchFilter("songs")));
        check("filtro albums a album",
                "album".equals(OmegaMotor.normalizeSearchFilter("albums")));
        check("filtro artists a artist",
                "artist".equals(
                        OmegaMotor.normalizeSearchFilter("artists")));
        check("filtro song intacto",
                "song".equals(OmegaMotor.normalizeSearchFilter("song")));

        // Bug toque 0.2: la cancion tocada debe seleccionarse siempre.
        OmegaExtractor.Item song = new OmegaExtractor.Item();
        song.type = "song"; song.id = "abc123"; song.title = "NO";
        OmegaExtractor.Item artist = new OmegaExtractor.Item();
        artist.type = "artist"; artist.browseId = "UCx";
        artist.title = "Odisseo";
        OmegaExtractor.Item dead = new OmegaExtractor.Item();
        dead.type = "song"; dead.title = "Sin id";
        check("toque cancion reproduce",
                SonaviaLogic.tapAction(song)
                        == SonaviaLogic.TapAction.PLAY);
        check("toque artista abre",
                SonaviaLogic.tapAction(artist)
                        == SonaviaLogic.TapAction.BROWSE);
        check("toque sin id no hace nada",
                SonaviaLogic.tapAction(dead)
                        == SonaviaLogic.TapAction.NONE);
        List<OmegaExtractor.Item> ctx = new ArrayList<>();
        ctx.add(artist); ctx.add(dead); ctx.add(song);
        List<OmegaExtractor.Item> queue =
                SonaviaLogic.selectionQueue(ctx, song);
        check("cola solo reproducibles", queue.size() == 1);
        check("tocada en su indice",
                SonaviaLogic.indexOfSelected(queue, song) == 0);
        List<OmegaExtractor.Item> solo =
                SonaviaLogic.selectionQueue(null, song);
        check("contexto vacio no pierde la tocada",
                solo.size() == 1
                        && SonaviaLogic.indexOfSelected(solo, song) == 0);
        OmegaExtractor.Item copy = new OmegaExtractor.Item();
        copy.type = "song"; copy.id = "abc123"; copy.title = "NO";
        check("indice por id aunque sea copia",
                SonaviaLogic.indexOfSelected(queue, copy) == 0);

        // Barra de tiempo: duración real y avance proporcional.
        check("duracion del reproductor manda",
                SonaviaLogic.effectiveDurationMs(213000, "3:33")
                        == 213000);
        check("sin duracion del reproductor usa catalogo",
                SonaviaLogic.effectiveDurationMs(0, "3:33") == 213000);
        check("sin ninguna duracion queda cero",
                SonaviaLogic.effectiveDurationMs(0, "") == 0);
        check("progreso proporcional a mitad",
                SonaviaLogic.seekProgress(49000, 213000) == 49000);
        check("progreso nunca pasa del total",
                SonaviaLogic.seekProgress(999000, 213000) == 213000);
        check("progreso sin duracion es cero, no llena",
                SonaviaLogic.seekProgress(49000, 0) == 0);

        System.out.println("SonaviaLogicTest: " + pass + " PASS, "
                + fail + " FAIL");
        if (fail > 0) System.exit(1);
    }
}
