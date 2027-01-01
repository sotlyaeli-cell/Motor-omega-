package com.arias.sonavia;

import com.arias.extractoromega.OmegaExtractor;
import com.arias.extractoromega.OmegaMotor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Logica pura de Sonavia: textos y reglas sin Android, probables. */
public final class SonaviaLogic {
    private SonaviaLogic() { }

    /** Qué hace el toque en una fila: reproducir, abrir o nada. */
    public enum TapAction { PLAY, BROWSE, NONE }

    public static TapAction tapAction(OmegaExtractor.Item item) {
        if (item == null) return TapAction.NONE;
        if (item.playable()) return TapAction.PLAY;
        if (item.browseId != null && !item.browseId.isEmpty())
            return TapAction.BROWSE;
        return TapAction.NONE;
    }

    /**
     * Cola reproducible para la selección: solo items con id, y la
     * canción tocada siempre dentro (si el contexto no la traía,
     * entra sola). Así el toque nunca se pierde por contexto vacío
     * o por posición calculada sobre otra lista.
     */
    public static List<OmegaExtractor.Item> selectionQueue(
            List<OmegaExtractor.Item> context,
            OmegaExtractor.Item selected) {
        List<OmegaExtractor.Item> out = new ArrayList<>();
        if (context != null)
            for (OmegaExtractor.Item it : context)
                if (it != null && it.playable()) out.add(it);
        if (selected != null && selected.playable()
                && indexOfSelected(out, selected) < 0)
            out.add(selected);
        return out;
    }

    /** Posición de la tocada en la cola, por identidad o por id. */
    public static int indexOfSelected(List<OmegaExtractor.Item> queue,
            OmegaExtractor.Item selected) {
        if (queue == null || selected == null) return -1;
        for (int i = 0; i < queue.size(); i++) {
            OmegaExtractor.Item it = queue.get(i);
            if (it == selected) return i;
            if (it != null && selected.id != null
                    && selected.id.equals(it.id)) return i;
        }
        return -1;
    }

    public static String branchLabel(OmegaMotor.Branch b) {
        if (b == null) return "—";
        switch (b) {
            case HLS_IOS_PRODUCER: return "HLS principal";
            case CLASSIC_IOS_PRODUCER: return "Clásica IOS_PRODUCER";
            case CLASSIC_VISIONOS: return "Clásica VISIONOS";
            case HLS_VISIONOS: return "HLS último recurso";
            default: return "WEB_REMIX cazador (respaldo)";
        }
    }

    /**
     * Duración efectiva para la barra: la del reproductor si la
     * conoce; si no (archivo progresivo/HLS sin duración), la que
     * trae la canción del catálogo. Sin esto la barra nacía con
     * máximo 1000 y posición 49000: llena como barra de carga y
     * total en 0:00.
     */
    public static long effectiveDurationMs(long playerDurationMs,
            String itemDuration) {
        if (playerDurationMs > 0) return playerDurationMs;
        int sec = OmegaExtractor.parseDurationSeconds(itemDuration);
        return sec > 0 ? sec * 1000L : 0;
    }

    /** Progreso de la barra, proporcional y nunca fuera de rango. */
    public static int seekProgress(long positionMs, long durationMs) {
        if (durationMs <= 0) return 0;
        long p = Math.max(0, Math.min(positionMs, durationMs));
        return (int) p;
    }

    public static String formatMs(long ms) {
        if (ms < 0) ms = 0;
        long s = ms / 1000;
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024)
            return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    /** Nombre de archivo seguro por cancion, sin datos sensibles. */
    public static String cacheName(String videoId) {
        String id = videoId == null ? "sin-id"
                : videoId.replaceAll("[^A-Za-z0-9_-]", "_");
        return id + ".audio";
    }

    public static boolean isYouTubeLink(String text) {
        if (text == null) return false;
        String t = text.trim().toLowerCase(Locale.US);
        return t.contains("youtube.com/") || t.contains("youtu.be/")
                || t.contains("music.youtube.com/");
    }

    public static String extractVideoId(String text) {
        if (text == null) return null;
        String t = text.trim();
        int v = t.indexOf("v=");
        if (v >= 0) {
            String rest = t.substring(v + 2);
            int end = rest.length();
            for (int i = 0; i < rest.length(); i++) {
                char c = rest.charAt(i);
                if (!(Character.isLetterOrDigit(c) || c == '-' || c == '_')) {
                    end = i; break;
                }
            }
            if (end >= 6) return rest.substring(0, end);
        }
        int be = t.indexOf("youtu.be/");
        if (be >= 0) {
            String rest = t.substring(be + 9);
            int end = rest.length();
            for (int i = 0; i < rest.length(); i++) {
                char c = rest.charAt(i);
                if (!(Character.isLetterOrDigit(c) || c == '-' || c == '_')) {
                    end = i; break;
                }
            }
            if (end >= 6) return rest.substring(0, end);
        }
        return null;
    }
}
