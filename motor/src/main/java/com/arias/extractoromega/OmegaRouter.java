package com.arias.extractoromega;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * OMEGA ROUTER (2026-12-29): selector adaptativo entre mecanismos de
 * entrega compatibles — CLASSIC (enlace directo) y HLS (segmentos).
 *
 * No es una ruleta para esconder una ruta ni saltar límites: elige el
 * mecanismo saludable que hoy entrega completo, deja descansar el que
 * falla y aprende en el dispositivo. Salud = disponibilidad,
 * integridad de la entrega, latencia reciente (penaliza si una
 * entrega tarda >3x la mediana histórica del mecanismo: velocidad
 * puntual no es salud), errores consecutivos y compatibilidad
 * (si un mecanismo no está disponible para esta canción, no entra).
 *
 * Pesos iniciales 60/40 que aprenden y se persisten en el estado del
 * extractor. Cortacircuitos independiente por mecanismo: 3 fallos
 * seguidos enfrían solo ese mecanismo, nunca el otro. Ante
 * anti-bot/429 el router no busca otra identidad: enfría y avisa.
 */
public final class OmegaRouter {

    public enum Mechanism { CLASSIC, HLS }

    public static final class Health {
        double weight;
        int ok;
        int fail;
        int consecutiveFails;
        long cooldownUntil;
        long lastLatencyMs = -1;
        String lastDetail = "";
        final List<Long> latencies = new ArrayList<>();

        Health(double weight) { this.weight = weight; }

        synchronized long medianLatencyMs() {
            if (latencies.isEmpty()) return -1;
            List<Long> copy = new ArrayList<>(latencies);
            Collections.sort(copy);
            return copy.get(copy.size() / 2);
        }
        synchronized boolean cooled(long now) { return cooldownUntil > now; }
    }

    private static final double MIN_WEIGHT = 0.05;
    private static final double MAX_WEIGHT = 0.95;
    private static final int MAX_LATENCY_HISTORY = 12;
    private static final long COOLDOWN_MS = 5 * 60_000L;

    private final Health classic = new Health(0.60);
    private final Health hls = new Health(0.40);
    private final Random random;

    public OmegaRouter() { this(new Random()); }
    public OmegaRouter(Random random) { this.random = random != null ? random : new Random(); }

    private Health health(Mechanism m) { return m == Mechanism.HLS ? hls : classic; }

    /** Peso efectivo: enfriado = 0; el otro se queda con todo. */
    public synchronized double effectiveWeight(Mechanism m) {
        long now = System.currentTimeMillis();
        Health a = health(m), b = health(other(m));
        synchronized (a) { synchronized (b) {
            if (a.cooled(now)) return 0.0;
            if (b.cooled(now)) return 1.0;
            double sum = a.weight + b.weight;
            return sum <= 0 ? 0.5 : a.weight / sum;
        } }
    }

    public synchronized double weight(Mechanism m) {
        Health h = health(m);
        synchronized (h) { return h.weight; }
    }

    public synchronized boolean cooled(Mechanism m) {
        Health h = health(m);
        synchronized (h) { return h.cooled(System.currentTimeMillis()); }
    }

    public static Mechanism other(Mechanism m) {
        return m == Mechanism.HLS ? Mechanism.CLASSIC : Mechanism.HLS;
    }

    /**
     * Elige mecanismo entre los disponibles y no enfriados, ponderado
     * por salud. Devuelve null si ninguno está disponible/enfriado
     * todo: el llamador avisa y espera, no fuerza.
     */
    public synchronized Mechanism pick(boolean classicAvailable, boolean hlsAvailable) {
        long now = System.currentTimeMillis();
        boolean cOk = classicAvailable && !classic.cooled(now);
        boolean hOk = hlsAvailable && !hls.cooled(now);
        if (!cOk && !hOk) return null;
        if (cOk && !hOk) return Mechanism.CLASSIC;
        if (hOk && !cOk) return Mechanism.HLS;
        double wc = effectiveWeight(Mechanism.CLASSIC);
        return random.nextDouble() < wc ? Mechanism.CLASSIC : Mechanism.HLS;
    }

    /** Orden de intento: elegido primero, el otro de respaldo. */
    public synchronized List<Mechanism> order(boolean classicAvailable,
                                              boolean hlsAvailable) {
        List<Mechanism> out = new ArrayList<>();
        Mechanism first = pick(classicAvailable, hlsAvailable);
        if (first == null) return out;
        out.add(first);
        Mechanism second = other(first);
        long now = System.currentTimeMillis();
        boolean secondOk = (second == Mechanism.CLASSIC ? classicAvailable : hlsAvailable)
                && !health(second).cooled(now);
        if (secondOk) out.add(second);
        return out;
    }

    /**
     * Registra una entrega. Integridad mala cuenta como fallo aunque
     * haya bajado rápido. Latencia >3x la mediana histórica penaliza
     * aunque la entrega sea íntegra (estrangulamiento sostenido).
     */
    public synchronized void recordSuccess(Mechanism m, long latencyMs,
                                           boolean integrityOk, String detail) {
        if (!integrityOk) {
            recordFailure(m, latencyMs, "integridad: entrega truncada o no cuadra");
            return;
        }
        Health h = health(m);
        synchronized (h) {
            long median = h.medianLatencyMs();
            boolean slow = median > 0 && h.latencies.size() >= 3
                    && latencyMs > 3 * median;
            h.ok++;
            h.consecutiveFails = 0;
            h.cooldownUntil = 0;
            if (latencyMs >= 0) {
                h.lastLatencyMs = latencyMs;
                h.latencies.add(latencyMs);
                while (h.latencies.size() > MAX_LATENCY_HISTORY)
                    h.latencies.remove(0);
            }
            if (detail != null && !detail.isEmpty()) h.lastDetail = detail;
            if (slow) {
                h.weight = clamp(h.weight * 0.65);
                h.lastDetail = "lento: " + latencyMs + " ms (>3x mediana "
                        + median + " ms), pierde peso";
            } else {
                h.weight = clamp(h.weight + 0.03);
            }
        }
        normalize();
    }

    /** Fallo de entrega: pierde peso; 3 seguidos enfrían solo este mecanismo. */
    public synchronized void recordFailure(Mechanism m, long latencyMs, String detail) {
        Health h = health(m);
        synchronized (h) {
            h.fail++;
            h.consecutiveFails++;
            if (latencyMs >= 0) h.lastLatencyMs = latencyMs;
            if (detail != null && !detail.isEmpty()) h.lastDetail = detail;
            h.weight = clamp(h.weight * 0.72);
            if (h.consecutiveFails >= 3)
                h.cooldownUntil = System.currentTimeMillis() + COOLDOWN_MS;
        }
        normalize();
    }

    /**
     * Anti-bot/429 en un mecanismo: se enfría ese mecanismo y se avisa.
     * No se rota identidad ni se reintenta en bucle.
     */
    public synchronized void recordBotBlocked(Mechanism m, long cooldownMs,
                                              String detail) {
        Health h = health(m);
        synchronized (h) {
            h.fail++;
            h.consecutiveFails++;
            h.cooldownUntil = System.currentTimeMillis()
                    + Math.max(cooldownMs, 60_000L);
            h.weight = clamp(h.weight * 0.6);
            h.lastDetail = detail == null || detail.isEmpty()
                    ? "anti-bot/429: mecanismo enfriado" : detail;
        }
        normalize();
    }

    private static double clamp(double w) {
        return Math.max(MIN_WEIGHT, Math.min(MAX_WEIGHT, w));
    }

    private void normalize() {
        synchronized (classic) { synchronized (hls) {
            double sum = classic.weight + hls.weight;
            if (sum <= 0) { classic.weight = 0.6; hls.weight = 0.4; return; }
            classic.weight = clamp(classic.weight / sum);
            hls.weight = clamp(1.0 - classic.weight);
        } }
    }

    /** Validador de integridad compartido CLASSIC/HLS. */
    public static boolean validateIntegrity(long bytes, long expectedBytes) {
        if (bytes <= 0) return false;
        if (expectedBytes <= 0) return true;
        double ratio = (double) bytes / (double) expectedBytes;
        return ratio >= 0.98 && ratio <= 1.02;
    }

    public synchronized String diagnosticsText() {
        long now = System.currentTimeMillis();
        StringBuilder b = new StringBuilder("OMEGA ROUTER");
        for (Mechanism m : Mechanism.values()) {
            Health h = health(m);
            synchronized (h) {
                b.append(" · ").append(m)
                 .append(" peso=").append(String.format(java.util.Locale.US,
                         "%.2f", effectiveWeight(m)))
                 .append(" ok=").append(h.ok)
                 .append(" fail=").append(h.fail)
                 .append(" seguidos=").append(h.consecutiveFails)
                 .append(h.cooled(now) ? " ENFRIADO" : "")
                 .append(h.lastLatencyMs >= 0
                         ? " lat=" + h.lastLatencyMs + " ms" : "")
                 .append(h.lastDetail.isEmpty() ? "" : " (" + h.lastDetail + ")");
            }
        }
        return b.toString();
    }

    // ---------- persistencia en el estado del extractor ----------

    public synchronized String exportState() {
        synchronized (classic) { synchronized (hls) {
            return "cw=" + classic.weight + ";hw=" + hls.weight
                    + ";cok=" + classic.ok + ";cf=" + classic.fail
                    + ";hok=" + hls.ok + ";hf=" + hls.fail
                    + ";clat=" + joinLatencies(classic)
                    + ";hlat=" + joinLatencies(hls);
        } }
    }

    private static String joinLatencies(Health h) {
        StringBuilder b = new StringBuilder();
        for (Long l : h.latencies) {
            if (b.length() > 0) b.append(',');
            b.append(l);
        }
        return b.toString();
    }

    public synchronized void restoreState(String state) {
        if (state == null || state.isEmpty()) return;
        try {
            for (String pair : state.split(";")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String k = pair.substring(0, eq), v = pair.substring(eq + 1);
                synchronized (classic) { synchronized (hls) {
                    if (k.equals("cw")) classic.weight = clamp(Double.parseDouble(v));
                    else if (k.equals("hw")) hls.weight = clamp(Double.parseDouble(v));
                    else if (k.equals("cok")) classic.ok = Integer.parseInt(v);
                    else if (k.equals("cf")) classic.fail = Integer.parseInt(v);
                    else if (k.equals("hok")) hls.ok = Integer.parseInt(v);
                    else if (k.equals("hf")) hls.fail = Integer.parseInt(v);
                    else if (k.equals("clat")) fillLatencies(classic, v);
                    else if (k.equals("hlat")) fillLatencies(hls, v);
                } }
            }
            normalize();
        } catch (Exception ignored) { /* estado viejo/roto: pesos iniciales */ }
    }

    private static void fillLatencies(Health h, String v) {
        h.latencies.clear();
        if (v == null || v.isEmpty()) return;
        for (String s : v.split(",")) {
            try { h.latencies.add(Long.parseLong(s.trim())); }
            catch (Exception ignored) { }
            while (h.latencies.size() > MAX_LATENCY_HISTORY) h.latencies.remove(0);
        }
    }
}
