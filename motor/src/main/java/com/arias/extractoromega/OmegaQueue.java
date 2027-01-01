package com.arias.extractoromega;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Cola de reproducción que nunca se queda colgada: si una canción está
 * muerta (no resuelve audio), la salta y sigue con la siguiente; precarga
 * el audio de la que sigue para que el cambio sea instantáneo.
 */
public final class OmegaQueue {

    public interface Resolver {
        OmegaExtractor.Audio resolve(OmegaExtractor.Item item) throws Exception;
    }

    private final List<OmegaExtractor.Item> items = new ArrayList<>();
    private final Set<String> seen = new HashSet<>();
    private int index = -1;
    private OmegaExtractor.Audio preloaded;
    private String preloadedId;
    public final List<String> skipped = new ArrayList<>();

    public synchronized void setQueue(List<OmegaExtractor.Item> queue, int startAt) {
        items.clear(); seen.clear(); skipped.clear();
        for (OmegaExtractor.Item it : queue)
            if (it.playable() && seen.add(it.key())) items.add(it);
        index = Math.max(-1, Math.min(startAt - 1, items.size() - 1));
        preloaded = null; preloadedId = null;
    }

    /** Agrega sin repetidas (continuación de radio/playlist). Devuelve cuántas entraron. */
    public synchronized int addAll(List<OmegaExtractor.Item> more) {
        int added = 0;
        for (OmegaExtractor.Item it : more)
            if (it.playable() && seen.add(it.key())) { items.add(it); added++; }
        return added;
    }

    public synchronized int size() { return items.size(); }
    public synchronized int index() { return index; }
    public synchronized OmegaExtractor.Item current() {
        return index >= 0 && index < items.size() ? items.get(index) : null;
    }
    public synchronized List<OmegaExtractor.Item> items() { return new ArrayList<>(items); }

    public static final class Next {
        public OmegaExtractor.Item item;
        public OmegaExtractor.Audio audio;
    }

    private volatile boolean stoppedByNetwork;

    /** true si el último nextPlayable devolvió null por falta de red. */
    public boolean stoppedByNetwork() { return stoppedByNetwork; }

    /**
     * Avanza hasta la siguiente canción que sí resuelve audio.
     * Las muertas quedan registradas en skipped y no detienen la cola.
     */
    public Next nextPlayable(Resolver resolver) {
        stoppedByNetwork = false;
        while (true) {
            OmegaExtractor.Item candidate;
            synchronized (this) {
                if (index + 1 >= items.size()) return null;
                candidate = items.get(++index);
            }
            try {
                OmegaExtractor.Audio audio;
                synchronized (this) {
                    if (preloaded != null && candidate.id.equals(preloadedId)
                            && !preloaded.expired()) {
                        audio = preloaded;
                    } else audio = null;
                    preloaded = null; preloadedId = null;
                }
                if (audio == null) audio = resolver.resolve(candidate);
                if (audio == null || audio.url == null)
                    throw new IllegalStateException("sin enlace");
                Next n = new Next();
                n.item = candidate; n.audio = audio;
                return n;
            } catch (Exception e) {
                boolean sinRed = e instanceof OmegaExtractor.AudioResolveException
                        ? ((OmegaExtractor.AudioResolveException) e).networkFailure
                        : OmegaExtractor.isNetworkError(e);
                synchronized (this) {
                    if (sinRed) {
                        // Sin red no es canción muerta: se deja pendiente.
                        int at = items.indexOf(candidate);
                        if (at >= 0 && at == index) index--;
                        stoppedByNetwork = true;
                        return null;
                    }
                    skipped.add(candidate.title + " (" + e.getMessage() + ")");
                }
            }
        }
    }

    /** Precarga el audio de la siguiente canción (en el hilo que llame). */
    public void preloadNext(Resolver resolver) {
        OmegaExtractor.Item candidate;
        synchronized (this) {
            if (index + 1 >= items.size()) return;
            candidate = items.get(index + 1);
            if (candidate.id.equals(preloadedId) && preloaded != null) return;
        }
        try {
            OmegaExtractor.Audio audio = resolver.resolve(candidate);
            synchronized (this) { preloaded = audio; preloadedId = candidate.id; }
        } catch (Exception ignored) {
            // Si la siguiente está muerta, nextPlayable la saltará al llegar.
        }
    }

    public synchronized boolean hasPreloaded() { return preloaded != null; }

    // ---------- edición de la cola (el índice sigue a la canción actual) ----------

    /**
     * Mueve la canción de from a to. Si la movida era la actual, el índice
     * la sigue; si cruza la actual, el índice se corre para seguir apuntando
     * a la misma canción. False si algún índice está fuera de rango.
     */
    public synchronized boolean move(int from, int to) {
        if (from < 0 || from >= items.size() || to < 0 || to >= items.size()) return false;
        if (from == to) return true;
        OmegaExtractor.Item it = items.remove(from);
        items.add(to, it);
        if (index == from) index = to;
        else if (from < index && to >= index) index--;
        else if (from > index && to <= index) index++;
        preloaded = null; preloadedId = null; // la siguiente pudo cambiar
        return true;
    }

    /**
     * Quita la canción en at y la devuelve (null si at está fuera de rango).
     * Si era la actual, el índice retrocede uno para que nextPlayable()
     * avance a la que seguía; si era anterior a la actual, el índice se
     * corre y la actual no cambia. La quitada puede volver a agregarse.
     */
    public synchronized OmegaExtractor.Item removeAt(int at) {
        if (at < 0 || at >= items.size()) return null;
        OmegaExtractor.Item removed = items.remove(at);
        seen.remove(removed.key());
        if (at <= index) index--;
        if (items.isEmpty()) index = -1;
        preloaded = null; preloadedId = null;
        return removed;
    }

    /**
     * Inserta para que suene justo después de la actual (al principio si aún
     * no hay actual). Sin duplicados: false si ya está en la cola o el item
     * no es reproducible.
     */
    public synchronized boolean insertNext(OmegaExtractor.Item item) {
        if (item == null || !item.playable() || !seen.add(item.key())) return false;
        items.add(index + 1, item);
        preloaded = null; preloadedId = null; // la siguiente ahora es esta
        return true;
    }

    /** Agrega al final sin duplicados. False si ya estaba o no es reproducible. */
    public synchronized boolean append(OmegaExtractor.Item item) {
        if (item == null || !item.playable() || !seen.add(item.key())) return false;
        items.add(item);
        return true;
    }
}
