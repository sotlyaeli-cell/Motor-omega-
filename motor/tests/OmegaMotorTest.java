package com.arias.extractoromega;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Pruebas offline del MOTOR OMEGA UNICO (OmegaMotor): ramas que
 * devuelven o se destruyen, aprendizaje local, colision, anti-bot
 * sin circuito global, torre/buzon y redaccion. Sin red: el
 * recorrido de ramas se inyecta.
 */
public final class OmegaMotorTest {
    static int pass;
    static int fail;

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + " — " + detail);
        if (ok) pass++; else fail++;
    }

    static OmegaMotor.Outcome outcome(OmegaMotor.Branch b, boolean complete,
            long bytes, OmegaMotor.Failure f) {
        OmegaMotor.Outcome o = new OmegaMotor.Outcome();
        o.branch = b;
        o.complete = complete;
        o.bytes = bytes;
        o.failure = f;
        o.latencyMs = 100;
        return o;
    }

    /** Ejecutor falso: resultado por rama y registro de aperturas. */
    static final class Fake implements OmegaMotor.BranchExecutor {
        final Map<OmegaMotor.Branch, OmegaMotor.Outcome> script =
                new EnumMap<>(OmegaMotor.Branch.class);
        final List<OmegaMotor.Branch> opened = new ArrayList<>();

        public OmegaMotor.Outcome run(OmegaMotor.Branch branch,
                String videoId, OmegaExtractor.Quality quality, File dest,
                OmegaDownloader.Progress progress,
                OmegaDownloader.CancelToken token,
                OmegaExtractor.Diag diag) {
            opened.add(branch);
            OmegaMotor.Outcome o = script.get(branch);
            if (o == null) o = outcome(branch, false, 0,
                    OmegaMotor.Failure.UNAVAILABLE);
            // Copia: el motor anota sobre el resultado.
            OmegaMotor.Outcome c = outcome(branch, o.complete, o.bytes,
                    o.failure);
            c.expectedBytes = o.expectedBytes;
            c.segments = o.segments;
            c.segmentsDone = o.segmentsDone;
            c.collisionKey = o.collisionKey;
            c.detail = o.detail;
            c.file = dest;
            return c;
        }
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("omega-motor-test").toFile();
        File dest = new File(dir, "cancion.m4a");

        // 1. Orden de politica: HLS IOS abre, WEB_REMIX cierra.
        OmegaMotor m = new OmegaMotor();
        List<OmegaMotor.Branch> order = m.branchOrder();
        check("principales solo probadas: HLS-IOS > CLASSIC-IOS, "
                + "VISIONOS y WEB al final",
                order.get(0) == OmegaMotor.Branch.HLS_IOS_PRODUCER
                        && order.get(1)
                                == OmegaMotor.Branch.CLASSIC_IOS_PRODUCER
                        && order.get(2)
                                == OmegaMotor.Branch.CLASSIC_VISIONOS
                        && order.get(3) == OmegaMotor.Branch.HLS_VISIONOS
                        && order.get(4)
                                == OmegaMotor.Branch.WEB_REMIX_CAZADOR
                        && m.branchWeight(
                                OmegaMotor.Branch.HLS_IOS_PRODUCER) == 0.50
                        && m.branchWeight(OmegaMotor.Branch
                                .CLASSIC_IOS_PRODUCER) == 0.35
                        && m.branchWeight(
                                OmegaMotor.Branch.WEB_REMIX_CAZADOR) < 0.05,
                order.toString());

        // 1b. VISIONOS clasica solo sube con memoria local fuerte.
        OmegaMotor mv = new OmegaMotor();
        mv.restoreState("{\"branches\":{\"CLASSIC_VISIONOS\":"
                + "{\"weight\":0.30,\"ok\":9,\"fail\":0}}}");
        check("VISIONOS sube al grupo principal solo con peso local",
                mv.branchOrder().indexOf(
                        OmegaMotor.Branch.CLASSIC_VISIONOS) <= 2
                        && mv.branchOrder().get(0)
                                == OmegaMotor.Branch.HLS_IOS_PRODUCER,
                mv.branchOrder().toString());

        // 2. Rama principal devuelve: las demas ni se abren.
        Fake f = new Fake();
        f.script.put(OmegaMotor.Branch.HLS_IOS_PRODUCER,
                outcome(OmegaMotor.Branch.HLS_IOS_PRODUCER, true,
                        3_400_000, OmegaMotor.Failure.NONE));
        m.setBranchExecutorForTest(f);
        OmegaMotor.Outcome o = m.download("vid", OmegaExtractor.Quality.AAC,
                dest, null, null, null);
        check("HLS principal devuelve y cierra los demas portales",
                o.survived() && f.opened.size() == 1,
                "abiertas=" + f.opened + " bytes=" + o.bytes);
        check("tabla de caminos anota DEVUELVE",
                m.lastPathTable().toString().contains("DEVUELVE"),
                m.lastPathTable().toString());

        // 3. Resolver no es sobrevivir: completa bajo 1 MB no cuenta
        //    si la cancion pesa mas; cae a la siguiente rama.
        OmegaMotor m2 = new OmegaMotor();
        Fake f2 = new Fake();
        OmegaMotor.Outcome small = outcome(
                OmegaMotor.Branch.HLS_IOS_PRODUCER, true, 900_000,
                OmegaMotor.Failure.NONE);
        small.expectedBytes = 3_400_000;
        f2.script.put(OmegaMotor.Branch.HLS_IOS_PRODUCER, small);
        f2.script.put(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER,
                outcome(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER, true, 3_400_000,
                        OmegaMotor.Failure.NONE));
        m2.setBranchExecutorForTest(f2);
        o = m2.download("vid", OmegaExtractor.Quality.AAC, dest,
                null, null, null);
        check("completa bajo 1 MB con esperado mayor no sobrevive",
                o.branch == OmegaMotor.Branch.CLASSIC_IOS_PRODUCER && o.survived()
                        && f2.opened.size() == 2,
                "abiertas=" + f2.opened);
        check("la rama truncada pierde peso, la que devuelve gana",
                m2.branchWeight(OmegaMotor.Branch.HLS_IOS_PRODUCER) < 0.50
                        && m2.branchWeight(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER)
                                > 0.35,
                "hls=" + m2.branchWeight(OmegaMotor.Branch.HLS_IOS_PRODUCER)
                        + " classic="
                        + m2.branchWeight(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER));

        // 4. HLS solo cuenta entero: segmentos incompletos muere.
        OmegaMotor m3 = new OmegaMotor();
        Fake f3 = new Fake();
        OmegaMotor.Outcome seg = outcome(
                OmegaMotor.Branch.HLS_IOS_PRODUCER, true, 3_400_000,
                OmegaMotor.Failure.NONE);
        seg.segments = 41; seg.segmentsDone = 40;
        f3.script.put(OmegaMotor.Branch.HLS_IOS_PRODUCER, seg);
        f3.script.put(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER,
                outcome(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER, true, 3_400_000,
                        OmegaMotor.Failure.NONE));
        m3.setBranchExecutorForTest(f3);
        o = m3.download("vid", OmegaExtractor.Quality.AAC, dest,
                null, null, null);
        check("HLS 40/41 segmentos no cuenta como entero",
                o.branch == OmegaMotor.Branch.CLASSIC_IOS_PRODUCER,
                "abiertas=" + f3.opened);

        // 5. Anti-bot enfria SOLO esa rama, sin circuito global, y
        //    la siguiente rama sigue.
        OmegaMotor m4 = new OmegaMotor();
        Fake f4 = new Fake();
        f4.script.put(OmegaMotor.Branch.HLS_IOS_PRODUCER,
                outcome(OmegaMotor.Branch.HLS_IOS_PRODUCER, false, 0,
                        OmegaMotor.Failure.ANTI_BOT));
        f4.script.put(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER,
                outcome(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER, true, 3_400_000,
                        OmegaMotor.Failure.NONE));
        m4.setBranchExecutorForTest(f4);
        o = m4.download("vid", OmegaExtractor.Quality.AAC, dest,
                null, null, null);
        check("anti-bot destruye su rama y CLASSIC devuelve",
                o.survived()
                        && m4.branchCooled(
                                OmegaMotor.Branch.HLS_IOS_PRODUCER)
                        && !m4.extractor().circuitOpen(),
                "enfriada=" + m4.branchCooled(
                        OmegaMotor.Branch.HLS_IOS_PRODUCER)
                        + " circuitoGlobal="
                        + m4.extractor().circuitOpen());
        check("rama enfriada no se reabre en el siguiente intento",
                !m4.branchOrder().contains(
                        OmegaMotor.Branch.HLS_IOS_PRODUCER),
                m4.branchOrder().toString());

        // 6. HTTP 429 detiene todo: no se prueban mas ramas.
        OmegaMotor m5 = new OmegaMotor();
        Fake f5 = new Fake();
        f5.script.put(OmegaMotor.Branch.HLS_IOS_PRODUCER,
                outcome(OmegaMotor.Branch.HLS_IOS_PRODUCER, false, 0,
                        OmegaMotor.Failure.HTTP_429));
        f5.script.put(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER,
                outcome(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER, true, 3_400_000,
                        OmegaMotor.Failure.NONE));
        m5.setBranchExecutorForTest(f5);
        o = m5.download("vid", OmegaExtractor.Quality.AAC, dest,
                null, null, null);
        check("429 para sin bucle de ramas",
                !o.survived() && f5.opened.size() == 1,
                "abiertas=" + f5.opened);

        // 7. Colision: dos ramas con la misma clave de muerte; la
        //    segunda con esa clave no se abre.
        OmegaMotor m6 = new OmegaMotor();
        Fake f6 = new Fake();
        OmegaMotor.Outcome c1 = outcome(
                OmegaMotor.Branch.HLS_IOS_PRODUCER, false, 1_000_000,
                OmegaMotor.Failure.HTTP_403);
        // La rama muerta declara que CLASSIC converge al mismo
        // freno: ese portal no se abre.
        c1.collisionKey = OmegaMotor.Branch.CLASSIC_IOS_PRODUCER.name();
        OmegaMotor.Outcome c2 = outcome(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER,
                false, 1_000_000, OmegaMotor.Failure.HTTP_403);
        f6.script.put(OmegaMotor.Branch.HLS_IOS_PRODUCER, c1);
        f6.script.put(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER, c2);
        f6.script.put(OmegaMotor.Branch.HLS_VISIONOS,
                outcome(OmegaMotor.Branch.HLS_VISIONOS, true, 3_400_000,
                        OmegaMotor.Failure.NONE));
        m6.setBranchExecutorForTest(f6);
        o = m6.download("vid", OmegaExtractor.Quality.AAC, dest,
                null, null, null);
        check("colision: la rama convergente no se abre y la viva "
                + "devuelve",
                o.branch == OmegaMotor.Branch.HLS_VISIONOS
                        && o.survived()
                        && !f6.opened.contains(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER),
                "abiertas=" + f6.opened + " caminos="
                        + m6.lastPathTable());

        // 8. WEB_REMIX es respaldo final: solo entra si todo muere.
        OmegaMotor m7 = new OmegaMotor();
        Fake f7 = new Fake();
        for (OmegaMotor.Branch b : OmegaMotor.Branch.values())
            f7.script.put(b, outcome(b, false, 0,
                    OmegaMotor.Failure.HTTP_403));
        f7.script.put(OmegaMotor.Branch.WEB_REMIX_CAZADOR,
                outcome(OmegaMotor.Branch.WEB_REMIX_CAZADOR, true,
                        3_400_000, OmegaMotor.Failure.NONE));
        m7.setBranchExecutorForTest(f7);
        o = m7.download("vid", OmegaExtractor.Quality.AAC, dest,
                null, null, null);
        check("WEB_REMIX solo tras morir las directas",
                o.branch == OmegaMotor.Branch.WEB_REMIX_CAZADOR
                        && f7.opened.get(f7.opened.size() - 1)
                                == OmegaMotor.Branch.WEB_REMIX_CAZADOR,
                "abiertas=" + f7.opened);

        // 9. Sin puerta del cazador, WEB_REMIX duerme y se dice.
        OmegaMotor m8 = new OmegaMotor();
        check("diagnostico declara cazador dormido sin puerta",
                m8.diagnosticsText().contains("puerta dormida"),
                "sin hunter");

        // 10. Receta y cambio de reproductor.
        OmegaMotor m9 = new OmegaMotor();
        m9.setRecipe(new OmegaMotor.Recipe("e03ac44d",
                "cortar 3, voltear", true, false));
        boolean same = m9.notePlayerSeen("e03ac44d");
        boolean changed = m9.notePlayerSeen("4c4e7363");
        check("cambio de reproductor se detecta y la receta vieja "
                + "deja de ser usable",
                !same && changed && !m9.recipe().usable()
                        && "4c4e7363".equals(m9.recipe().player),
                "same=" + same + " changed=" + changed);

        // 11. Torre: mapa monotono, pista acotada, ordenes rechazadas.
        OmegaMotor m10 = new OmegaMotor();
        String r1 = m10.applyTowerMap("{\"version\":2,\"recipe\":"
                + "{\"player\":\"4c4e7363\",\"signatureOps\":\"9 mov\","
                + "\"nVerified\":true,\"rehunted\":true},"
                + "\"branchHints\":{\"CLASSIC\":0.99}}");
        double wClassic = m10.branchWeight(OmegaMotor.Branch.CLASSIC_IOS_PRODUCER);
        String rOld = m10.applyTowerMap("{\"version\":2}");
        String rScript = m10.applyTowerMap(
                "{\"version\":3,\"script\":\"rm -rf\"}");
        check("mapa de torre aplica receta y pista acotada a +-0.05",
                r1.isEmpty() && "4c4e7363".equals(m10.recipe().player)
                        && wClassic <= 0.41,
                "r=" + r1 + " pesoClassic=" + wClassic);
        check("mapa viejo/repetido y mapa con script se rechazan",
                !rOld.isEmpty() && !rScript.isEmpty()
                        && m10.towerMapVersion() == 2,
                "viejo=" + rOld + " script=" + rScript);

        // 12. Estado propio: ida y vuelta y corrupto no rompe.
        OmegaMotor m11 = new OmegaMotor();
        m11.restoreState(m10.exportState());
        m11.restoreState("{corrupto");
        check("estado del motor sobrevive ida y vuelta; corrupto no rompe",
                m11.towerMapVersion() == 2
                        && "4c4e7363".equals(m11.recipe().player),
                "version=" + m11.towerMapVersion());

        // 13. Redaccion: URLs firmadas y visitorData fuera.
        String dirty = "fallo https://rr1.googlevideo.com/videoplayback"
                + "?sig=SECRETO&n=abc visitorData=XYZ token=abc123";
        String clean = OmegaMotor.redact(dirty);
        check("redaccion quita URL firmada, visitorData y token",
                !clean.contains("googlevideo") && !clean.contains("SECRETO")
                        && !clean.contains("XYZ")
                        && !clean.contains("abc123"),
                clean);
        check("diagnostico JSON sin URLs ni secretos",
                !m10.diagnosticsJson().contains("http")
                        && m10.diagnosticsJson().contains("branches"),
                m10.diagnosticsJson());

        // 14. Biblioteca y cola delegadas en el mismo motor.
        OmegaExtractor.Item item = new OmegaExtractor.Item();
        item.type = "song"; item.id = "vid1"; item.title = "Prueba";
        item.subtitle = "Artista";
        m.library().record(item);
        m.library().toggleFavorite(item);
        m.queue().setQueue(java.util.Collections.singletonList(item), 0);
        check("biblioteca y cola viven en el motor unico",
                m.library().isFavorite("vid1")
                        && m.queue().size() == 1
                        && m.queue().items().get(0) == item,
                "fav=" + m.library().favoriteCount());

        System.out.println("OmegaMotorTest: " + pass + " PASS, "
                + fail + " FAIL");
        if (fail > 0) System.exit(1);
    }
}
