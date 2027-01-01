package com.arias.extractoromega;

import java.util.ArrayList;
import java.util.List;

/**
 * Registro agregado de TODO lo que se probó para una canción: resolución
 * por ruta, validación del enlace, descarga a caché y error del
 * reproductor. El error final muestra el registro completo; nunca se
 * pierden las rutas buenas que sí resolvieron (fallo de la 0.2, donde el
 * diagnóstico solo enseñaba las rutas malas del final).
 */
public final class AttemptLog {
    private final List<String> lines = new ArrayList<>();

    public synchronized void add(String line) {
        if (line == null || line.trim().isEmpty()) return;
        String l = line.trim();
        if (!lines.isEmpty() && lines.get(lines.size() - 1).equals(l)) return;
        lines.add(l);
    }

    public synchronized void clear() { lines.clear(); }

    public synchronized int size() { return lines.size(); }

    public synchronized List<String> lines() { return new ArrayList<>(lines); }

    /** Resumen en una línea para el error final y el diagnóstico copiable. */
    public synchronized String summary() {
        if (lines.isEmpty()) return "sin detalle de rutas";
        return String.join(" · ", lines);
    }
}
