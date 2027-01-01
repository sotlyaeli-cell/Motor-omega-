package com.arias.extractoromega;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Biblioteca local sin cuenta: historial, recomendaciones, favoritos,
 * listas propias, búsquedas recientes, posición por canción y ajustes.
 * Todo vive en el teléfono y se persiste con serialize()/restore()
 * (la app guarda ese texto en SharedPreferences).
 *
 * Formato de serialize(): la primera línea es "OMEGA-LIBRARY\t2" y cada
 * línea siguiente lleva una etiqueta (H historial, F favorito, P lista,
 * PI canción de lista, Q búsqueda, POS posición, SET ajuste) con campos
 * tabulados y escapados (\\, \t, \n, \r). restore() sigue leyendo el
 * formato viejo sin cabecera (solo historial, una línea tabulada por
 * entrada: id, título, subtítulo, portada, playedAt, plays), así que los
 * datos guardados por versiones anteriores no se pierden.
 *
 * Respaldo: exportBackup()/importBackup() usan JSON propio versionado
 * ({"format":"extractoromega-backup","version":1,...}). importBackup()
 * REEMPLAZA todo el contenido actual; valida formato y versión antes de
 * tocar nada y, si el JSON es inválido, lanza IllegalArgumentException
 * con un mensaje en español dejando los datos actuales intactos.
 */
public final class OmegaLibrary {

    public static final class Entry {
        public String id, title, subtitle, thumb;
        public long playedAt;
        public int plays;
    }

    public static final class Playlist {
        public String id, name;
        public List<OmegaExtractor.Item> items = new ArrayList<>();
    }

    private final List<Entry> history = new ArrayList<>();
    private final List<OmegaExtractor.Item> favorites = new ArrayList<>(); // reciente primero
    private final List<Playlist> playlists = new ArrayList<>();
    private final List<String> recentSearches = new ArrayList<>();        // reciente primero
    private final Map<String, int[]> positions = new LinkedHashMap<>();   // id -> {ms, durationMs}
    private final Map<String, String> settings = new LinkedHashMap<>();
    private long playlistSeq = 0;

    private static final int MAX_HISTORY = 300;
    private static final int MAX_SEARCHES = 20;
    private static final int MIN_RESUME_MS = 5000;

    // ---------- historial y recomendaciones (sin cambios de comportamiento) ----------

    public synchronized void record(OmegaExtractor.Item item) {
        if (item == null || !item.playable()) return;
        for (Entry e : history) {
            if (e.id.equals(item.id)) {
                e.plays++;
                e.playedAt = System.currentTimeMillis();
                e.title = item.title;
                e.subtitle = item.subtitle;
                e.thumb = item.thumb;
                sortHistory();
                return;
            }
        }
        Entry e = new Entry();
        e.id = item.id; e.title = item.title; e.subtitle = item.subtitle;
        e.thumb = item.thumb; e.plays = 1;
        e.playedAt = System.currentTimeMillis();
        history.add(0, e);
        while (history.size() > MAX_HISTORY) history.remove(history.size() - 1);
    }

    private void sortHistory() {
        Collections.sort(history, new Comparator<Entry>() {
            public int compare(Entry a, Entry b) { return Long.compare(b.playedAt, a.playedAt); }
        });
    }

    public synchronized List<Entry> history() { return new ArrayList<>(history); }
    public synchronized int size() { return history.size(); }

    /** Artistas más escuchados según el historial (para sembrar radio/búsqueda). */
    public synchronized List<String> topArtists(int limit) {
        Map<String, Integer> score = new HashMap<>();
        for (Entry e : history) {
            String artist = artistOf(e.subtitle);
            if (!artist.isEmpty())
                score.put(artist, (score.containsKey(artist) ? score.get(artist) : 0) + e.plays);
        }
        List<Map.Entry<String, Integer>> list = new ArrayList<>(score.entrySet());
        Collections.sort(list, new Comparator<Map.Entry<String, Integer>>() {
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                return Integer.compare(b.getValue(), a.getValue());
            }
        });
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : list) {
            out.add(e.getKey());
            if (out.size() >= limit) break;
        }
        return out;
    }

    static String artistOf(String subtitle) {
        if (subtitle == null) return "";
        String s = subtitle;
        for (String sep : new String[]{" • ", " · ", " - "}) {
            int i = s.indexOf(sep);
            if (i > 0) { s = s.substring(0, i); break; }
        }
        s = s.replaceFirst("^(Canción|Video|Episodio|Álbum|Sencillo)\\s*[•·-]\\s*", "").trim();
        return s;
    }

    private static Set<String> tokens(String text) {
        Set<String> out = new HashSet<>();
        if (text == null) return out;
        for (String w : text.toLowerCase().split("[^\\p{L}\\p{N}]+"))
            if (w.length() > 2) out.add(w);
        return out;
    }

    /** Ordena candidatos: artista conocido y palabras afines suben; lo ya oído baja. */
    public synchronized List<OmegaExtractor.Item> recommend(
            List<OmegaExtractor.Item> candidates, int limit) {
        Map<String, Integer> artistScore = new HashMap<>();
        Set<String> heardTokens = new HashSet<>();
        Set<String> heardIds = new HashSet<>();
        for (Entry e : history) {
            heardIds.add(e.id);
            String artist = artistOf(e.subtitle).toLowerCase();
            if (!artist.isEmpty())
                artistScore.put(artist,
                        (artistScore.containsKey(artist) ? artistScore.get(artist) : 0) + e.plays);
            heardTokens.addAll(tokens(e.title));
        }
        final Map<OmegaExtractor.Item, Integer> scores = new HashMap<>();
        List<OmegaExtractor.Item> pool = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (OmegaExtractor.Item it : candidates) {
            if (!it.playable() || !seen.add(it.key())) continue;
            int score = 0;
            String artist = artistOf(it.subtitle).toLowerCase();
            Integer as = artistScore.get(artist);
            if (as != null) score += as * 10;
            for (String t : tokens(it.title)) if (heardTokens.contains(t)) score += 2;
            if (heardIds.contains(it.id)) score -= 50;
            scores.put(it, score);
            pool.add(it);
        }
        Collections.sort(pool, new Comparator<OmegaExtractor.Item>() {
            public int compare(OmegaExtractor.Item a, OmegaExtractor.Item b) {
                return Integer.compare(scores.get(b), scores.get(a));
            }
        });
        if (pool.size() > limit) return new ArrayList<>(pool.subList(0, limit));
        return pool;
    }

    // ---------- favoritos ----------

    /** Marca/desmarca favorito. Devuelve true si quedó como favorito. */
    public synchronized boolean toggleFavorite(OmegaExtractor.Item item) {
        if (item == null || !item.playable()) return false;
        for (int i = 0; i < favorites.size(); i++) {
            if (favorites.get(i).id.equals(item.id)) {
                favorites.remove(i);
                return false;
            }
        }
        favorites.add(0, copyItem(item));
        return true;
    }

    public synchronized boolean isFavorite(String id) {
        if (id == null) return false;
        for (OmegaExtractor.Item it : favorites) if (id.equals(it.id)) return true;
        return false;
    }

    /** Favoritos, el más reciente primero, reconstruidos con su type guardado. */
    public synchronized List<OmegaExtractor.Item> favorites() {
        List<OmegaExtractor.Item> out = new ArrayList<>();
        for (OmegaExtractor.Item it : favorites) out.add(copyItem(it));
        return out;
    }

    public synchronized int favoriteCount() { return favorites.size(); }

    // ---------- listas propias ----------

    public synchronized Playlist createPlaylist(String name) {
        Playlist p = new Playlist();
        p.id = newPlaylistId();
        p.name = cleanName(name);
        playlists.add(p);
        return copyPlaylist(p);
    }

    public synchronized boolean deletePlaylist(String id) {
        for (int i = 0; i < playlists.size(); i++)
            if (playlists.get(i).id.equals(id)) { playlists.remove(i); return true; }
        return false;
    }

    public synchronized boolean renamePlaylist(String id, String name) {
        if (name == null || name.trim().isEmpty()) return false;
        Playlist p = findPlaylist(id);
        if (p == null) return false;
        p.name = name.trim();
        return true;
    }

    /** Agrega sin duplicados (por id). False si no existe la lista, el item no
     *  es reproducible o ya estaba en la lista. */
    public synchronized boolean addToPlaylist(String playlistId, OmegaExtractor.Item item) {
        Playlist p = findPlaylist(playlistId);
        if (p == null || item == null || !item.playable()) return false;
        for (OmegaExtractor.Item it : p.items) if (it.id.equals(item.id)) return false;
        p.items.add(copyItem(item));
        return true;
    }

    public synchronized boolean removeFromPlaylist(String playlistId, String itemId) {
        Playlist p = findPlaylist(playlistId);
        if (p == null || itemId == null) return false;
        for (int i = 0; i < p.items.size(); i++)
            if (itemId.equals(p.items.get(i).id)) { p.items.remove(i); return true; }
        return false;
    }

    public synchronized List<Playlist> playlists() {
        List<Playlist> out = new ArrayList<>();
        for (Playlist p : playlists) out.add(copyPlaylist(p));
        return out;
    }

    /** Copia de la lista o null si no existe. */
    public synchronized Playlist playlist(String id) {
        Playlist p = findPlaylist(id);
        return p == null ? null : copyPlaylist(p);
    }

    private Playlist findPlaylist(String id) {
        if (id == null) return null;
        for (Playlist p : playlists) if (id.equals(p.id)) return p;
        return null;
    }

    private String newPlaylistId() {
        String id;
        do {
            id = "pl-" + System.currentTimeMillis() + "-" + (++playlistSeq);
        } while (findPlaylist(id) != null);
        return id;
    }

    private static String cleanName(String name) {
        return name == null || name.trim().isEmpty() ? "Lista sin nombre" : name.trim();
    }

    // ---------- búsquedas recientes ----------

    /** Registra una búsqueda: reciente primero, sin duplicados (sin importar
     *  mayúsculas) y máximo 20. Vacías se ignoran. */
    public synchronized void recordSearch(String q) {
        if (q == null) return;
        String s = q.trim();
        if (s.isEmpty()) return;
        for (int i = recentSearches.size() - 1; i >= 0; i--)
            if (recentSearches.get(i).equalsIgnoreCase(s)) recentSearches.remove(i);
        recentSearches.add(0, s);
        while (recentSearches.size() > MAX_SEARCHES)
            recentSearches.remove(recentSearches.size() - 1);
    }

    public synchronized List<String> recentSearches() {
        return new ArrayList<>(recentSearches);
    }

    public synchronized void clearRecentSearches() { recentSearches.clear(); }

    // ---------- posición por canción (continuar donde ibas) ----------

    /**
     * Guarda la posición para reanudar. Si apenas empezó (&lt;5 s) o ya casi
     * terminó (&gt;95% de la duración, cuando se conoce), borra la posición
     * en vez de guardarla.
     */
    public synchronized void savePosition(String id, int ms, int durationMs) {
        if (id == null || id.isEmpty()) return;
        if (ms < MIN_RESUME_MS || (durationMs > 0 && ms > durationMs * 95L / 100L)) {
            positions.remove(id);
            return;
        }
        positions.put(id, new int[]{ms, Math.max(0, durationMs)});
    }

    /** Posición guardada en ms, o 0 si no hay. */
    public synchronized int positionFor(String id) {
        int[] p = id == null ? null : positions.get(id);
        return p == null ? 0 : p[0];
    }

    public synchronized void clearPosition(String id) {
        if (id != null) positions.remove(id);
    }

    // ---------- ajustes ----------

    /** Guarda un ajuste; valor null lo borra. Clave vacía se ignora. */
    public synchronized void putSetting(String k, String v) {
        if (k == null || k.trim().isEmpty()) return;
        if (v == null) settings.remove(k);
        else settings.put(k, v);
    }

    public synchronized String setting(String k, String def) {
        String v = k == null ? null : settings.get(k);
        return v == null ? def : v;
    }

    // ---------- respaldo JSON versionado ----------

    private static final String BACKUP_FORMAT = "extractoromega-backup";
    private static final int BACKUP_VERSION = 1;

    /** Respaldo legible con todo el contenido de la biblioteca. */
    public synchronized String exportBackup() {
        StringBuilder b = new StringBuilder();
        b.append("{\n");
        b.append("  \"format\": \"").append(BACKUP_FORMAT).append("\",\n");
        b.append("  \"version\": ").append(BACKUP_VERSION).append(",\n");
        b.append("  \"exportedAt\": ").append(System.currentTimeMillis()).append(",\n");

        b.append("  \"favorites\": [");
        for (int i = 0; i < favorites.size(); i++)
            b.append(i == 0 ? "\n    " : ",\n    ").append(itemJson(favorites.get(i)));
        b.append(favorites.isEmpty() ? "],\n" : "\n  ],\n");

        b.append("  \"playlists\": [");
        for (int i = 0; i < playlists.size(); i++) {
            Playlist p = playlists.get(i);
            b.append(i == 0 ? "\n    " : ",\n    ");
            b.append("{\"id\": \"").append(Json.esc(p.id))
             .append("\", \"name\": \"").append(Json.esc(p.name)).append("\", \"items\": [");
            for (int j = 0; j < p.items.size(); j++)
                b.append(j == 0 ? "\n      " : ",\n      ").append(itemJson(p.items.get(j)));
            b.append(p.items.isEmpty() ? "]}" : "\n    ]}");
        }
        b.append(playlists.isEmpty() ? "],\n" : "\n  ],\n");

        b.append("  \"history\": [");
        for (int i = 0; i < history.size(); i++) {
            Entry e = history.get(i);
            b.append(i == 0 ? "\n    " : ",\n    ");
            b.append("{\"id\": \"").append(Json.esc(nz(e.id)))
             .append("\", \"title\": \"").append(Json.esc(nz(e.title)))
             .append("\", \"subtitle\": \"").append(Json.esc(nz(e.subtitle)))
             .append("\", \"thumb\": \"").append(Json.esc(nz(e.thumb)))
             .append("\", \"playedAt\": ").append(e.playedAt)
             .append(", \"plays\": ").append(e.plays).append('}');
        }
        b.append(history.isEmpty() ? "],\n" : "\n  ],\n");

        b.append("  \"recentSearches\": [");
        for (int i = 0; i < recentSearches.size(); i++)
            b.append(i == 0 ? "" : ", ").append('"').append(Json.esc(recentSearches.get(i))).append('"');
        b.append("],\n");

        b.append("  \"positions\": {");
        boolean first = true;
        for (Map.Entry<String, int[]> e : positions.entrySet()) {
            b.append(first ? "\n    " : ",\n    ");
            first = false;
            b.append('"').append(Json.esc(e.getKey())).append("\": {\"ms\": ")
             .append(e.getValue()[0]).append(", \"durationMs\": ").append(e.getValue()[1]).append('}');
        }
        b.append(positions.isEmpty() ? "},\n" : "\n  },\n");

        b.append("  \"settings\": {");
        first = true;
        for (Map.Entry<String, String> e : settings.entrySet()) {
            b.append(first ? "\n    " : ",\n    ");
            first = false;
            b.append('"').append(Json.esc(e.getKey())).append("\": \"")
             .append(Json.esc(e.getValue())).append('"');
        }
        b.append(settings.isEmpty() ? "}\n" : "\n  }\n");
        b.append("}\n");
        return b.toString();
    }

    private static String itemJson(OmegaExtractor.Item it) {
        return "{\"type\": \"" + Json.esc(nz(it.type))
                + "\", \"id\": \"" + Json.esc(nz(it.id))
                + "\", \"browseId\": \"" + Json.esc(nz(it.browseId))
                + "\", \"title\": \"" + Json.esc(nz(it.title))
                + "\", \"subtitle\": \"" + Json.esc(nz(it.subtitle))
                + "\", \"duration\": \"" + Json.esc(nz(it.duration))
                + "\", \"thumb\": \"" + Json.esc(nz(it.thumb))
                + "\", \"section\": \"" + Json.esc(nz(it.section))
                + "\", \"explicit\": " + it.explicit
                + ", \"live\": " + it.live + "}";
    }

    /**
     * Importa un respaldo de exportBackup() REEMPLAZANDO todo el contenido
     * actual. Devuelve un mensaje en español con los conteos importados.
     * Si el JSON no es un respaldo válido (formato, versión o tipos),
     * lanza IllegalArgumentException y no toca los datos actuales: primero
     * se valida y construye todo en estructuras temporales y solo al final
     * se hace el reemplazo.
     */
    public synchronized String importBackup(String json) {
        if (json == null || json.trim().isEmpty())
            throw new IllegalArgumentException("El respaldo está vacío.");
        String trimmed = json.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}"))
            throw new IllegalArgumentException("El respaldo no es un JSON válido.");
        Object root;
        try {
            root = Json.parse(trimmed);
        } catch (Exception e) {
            throw new IllegalArgumentException("El respaldo no es un JSON válido: " + e.getMessage());
        }
        Map<String, Object> m = Json.obj(root);
        if (m == null)
            throw new IllegalArgumentException("El respaldo no es un JSON válido.");
        if (!BACKUP_FORMAT.equals(Json.str(m, "format")))
            throw new IllegalArgumentException(
                    "El archivo no es un respaldo de extractorOMEGA (falta el formato esperado).");
        Object version = m.get("version");
        if (!(version instanceof Number))
            throw new IllegalArgumentException("El respaldo no indica su versión.");
        int v = ((Number) version).intValue();
        if (v < 1 || v > BACKUP_VERSION)
            throw new IllegalArgumentException("Versión de respaldo no soportada: " + v
                    + " (esta versión entiende hasta la " + BACKUP_VERSION + ").");

        // Construir todo en temporal; cualquier error deja lo actual intacto.
        List<OmegaExtractor.Item> newFavorites = new ArrayList<>();
        Set<String> favIds = new HashSet<>();
        for (Object o : optArray(m, "favorites")) {
            OmegaExtractor.Item it = itemFromJson(o, "favoritos");
            if (favIds.add(it.id)) newFavorites.add(it);
        }

        List<Playlist> newPlaylists = new ArrayList<>();
        Set<String> playlistIds = new HashSet<>();
        int playlistSongs = 0;
        for (Object o : optArray(m, "playlists")) {
            Map<String, Object> pm = Json.obj(o);
            if (pm == null)
                throw new IllegalArgumentException("Respaldo inválido: una lista no es un objeto.");
            Playlist p = new Playlist();
            String pid = optString(pm, "id", "listas");
            p.id = pid == null || pid.isEmpty() || !playlistIds.add(pid)
                    ? "pl-importada-" + (++playlistSeq) + "-" + System.currentTimeMillis() : pid;
            playlistIds.add(p.id);
            p.name = cleanName(optString(pm, "name", "listas"));
            Set<String> seen = new HashSet<>();
            for (Object io : optArray(pm, "items")) {
                OmegaExtractor.Item it = itemFromJson(io, "listas");
                if (seen.add(it.id)) { p.items.add(it); playlistSongs++; }
            }
            newPlaylists.add(p);
        }

        List<Entry> newHistory = new ArrayList<>();
        Set<String> histIds = new HashSet<>();
        for (Object o : optArray(m, "history")) {
            Map<String, Object> em = Json.obj(o);
            if (em == null)
                throw new IllegalArgumentException("Respaldo inválido: una entrada del historial no es un objeto.");
            String id = optString(em, "id", "historial");
            if (id == null || id.isEmpty() || !histIds.add(id)) continue;
            Entry e = new Entry();
            e.id = id;
            e.title = nz(optString(em, "title", "historial"));
            e.subtitle = nz(optString(em, "subtitle", "historial"));
            e.thumb = nz(optString(em, "thumb", "historial"));
            e.playedAt = (long) optNumber(em, "playedAt", "historial", 0);
            e.plays = Math.max(1, (int) optNumber(em, "plays", "historial", 1));
            newHistory.add(e);
            if (newHistory.size() >= MAX_HISTORY) break;
        }
        Collections.sort(newHistory, new Comparator<Entry>() {
            public int compare(Entry a, Entry b) { return Long.compare(b.playedAt, a.playedAt); }
        });

        List<String> newSearches = new ArrayList<>();
        for (Object o : optArray(m, "recentSearches")) {
            if (!(o instanceof String))
                throw new IllegalArgumentException("Respaldo inválido: una búsqueda reciente no es texto.");
            String s = ((String) o).trim();
            boolean dup = false;
            for (String existing : newSearches)
                if (existing.equalsIgnoreCase(s)) { dup = true; break; }
            if (!s.isEmpty() && !dup && newSearches.size() < MAX_SEARCHES) newSearches.add(s);
        }

        Map<String, int[]> newPositions = new LinkedHashMap<>();
        Map<String, Object> posMap = optObject(m, "positions");
        if (posMap != null) {
            for (Map.Entry<String, Object> e : posMap.entrySet()) {
                int ms, durationMs = 0;
                if (e.getValue() instanceof Number) {
                    ms = ((Number) e.getValue()).intValue();
                } else {
                    Map<String, Object> pm = Json.obj(e.getValue());
                    if (pm == null)
                        throw new IllegalArgumentException(
                                "Respaldo inválido: la posición de " + e.getKey() + " no es válida.");
                    ms = (int) optNumber(pm, "ms", "posiciones", 0);
                    durationMs = Math.max(0, (int) optNumber(pm, "durationMs", "posiciones", 0));
                }
                // Mismas reglas que savePosition: <5 s o >95% no se reanuda.
                if (!e.getKey().isEmpty() && ms >= MIN_RESUME_MS
                        && !(durationMs > 0 && ms > durationMs * 95L / 100L))
                    newPositions.put(e.getKey(), new int[]{ms, durationMs});
            }
        }

        Map<String, String> newSettings = new LinkedHashMap<>();
        Map<String, Object> setMap = optObject(m, "settings");
        if (setMap != null) {
            for (Map.Entry<String, Object> e : setMap.entrySet()) {
                if (!(e.getValue() instanceof String))
                    throw new IllegalArgumentException(
                            "Respaldo inválido: el ajuste " + e.getKey() + " no es texto.");
                if (!e.getKey().trim().isEmpty()) newSettings.put(e.getKey(), (String) e.getValue());
            }
        }

        // Todo válido: reemplazar de una vez.
        history.clear(); history.addAll(newHistory);
        favorites.clear(); favorites.addAll(newFavorites);
        playlists.clear(); playlists.addAll(newPlaylists);
        recentSearches.clear(); recentSearches.addAll(newSearches);
        positions.clear(); positions.putAll(newPositions);
        settings.clear(); settings.putAll(newSettings);

        return "Respaldo importado: " + newFavorites.size() + " favoritos, "
                + newPlaylists.size() + " listas (" + playlistSongs + " canciones), "
                + newHistory.size() + " del historial, " + newSearches.size()
                + " búsquedas recientes, " + newPositions.size() + " posiciones y "
                + newSettings.size() + " ajustes.";
    }

    private static List<Object> optArray(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v == null) return new ArrayList<>();
        List<Object> arr = Json.arr(v);
        if (arr == null)
            throw new IllegalArgumentException("Respaldo inválido: \"" + key + "\" debe ser una lista.");
        return arr;
    }

    private static Map<String, Object> optObject(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v == null) return null;
        Map<String, Object> obj = Json.obj(v);
        if (obj == null)
            throw new IllegalArgumentException("Respaldo inválido: \"" + key + "\" debe ser un objeto.");
        return obj;
    }

    private static String optString(Map<String, Object> m, String key, String section) {
        Object v = m.get(key);
        if (v == null) return null;
        if (!(v instanceof String))
            throw new IllegalArgumentException(
                    "Respaldo inválido: \"" + key + "\" en " + section + " debe ser texto.");
        return (String) v;
    }

    private static double optNumber(Map<String, Object> m, String key, String section, double def) {
        Object v = m.get(key);
        if (v == null) return def;
        if (!(v instanceof Number))
            throw new IllegalArgumentException(
                    "Respaldo inválido: \"" + key + "\" en " + section + " debe ser un número.");
        return ((Number) v).doubleValue();
    }

    private static OmegaExtractor.Item itemFromJson(Object o, String section) {
        Map<String, Object> m = Json.obj(o);
        if (m == null)
            throw new IllegalArgumentException("Respaldo inválido: un elemento de " + section + " no es un objeto.");
        String id = optString(m, "id", section);
        if (id == null || id.isEmpty())
            throw new IllegalArgumentException("Respaldo inválido: un elemento de " + section + " no tiene id.");
        OmegaExtractor.Item it = new OmegaExtractor.Item();
        it.type = nz(optString(m, "type", section));
        if (it.type.isEmpty()) it.type = "song";
        it.id = id;
        String browseId = optString(m, "browseId", section);
        it.browseId = browseId == null || browseId.isEmpty() ? null : browseId;
        it.title = nz(optString(m, "title", section));
        it.subtitle = nz(optString(m, "subtitle", section));
        it.duration = nz(optString(m, "duration", section));
        it.thumb = nz(optString(m, "thumb", section));
        it.section = nz(optString(m, "section", section));
        it.explicit = optBool(m, "explicit", section);
        it.live = optBool(m, "live", section);
        return it;
    }

    private static boolean optBool(Map<String, Object> m, String key, String section) {
        Object v = m.get(key);
        if (v == null) return false;
        if (!(v instanceof Boolean))
            throw new IllegalArgumentException(
                    "Respaldo inválido: \"" + key + "\" en " + section + " debe ser verdadero/falso.");
        return (Boolean) v;
    }

    // ---------- persistencia serialize/restore (formato v2 + lectura del viejo) ----------

    public synchronized String serialize() {
        StringBuilder b = new StringBuilder();
        b.append("OMEGA-LIBRARY\t2\n");
        for (Entry e : history) {
            b.append("H\t").append(esc(e.id)).append('\t').append(esc(e.title)).append('\t')
             .append(esc(e.subtitle)).append('\t').append(esc(e.thumb)).append('\t')
             .append(e.playedAt).append('\t').append(e.plays).append('\n');
        }
        for (OmegaExtractor.Item it : favorites)
            b.append("F").append(itemFields(it)).append('\n');
        for (Playlist p : playlists) {
            b.append("P\t").append(esc(p.id)).append('\t').append(esc(p.name)).append('\n');
            for (OmegaExtractor.Item it : p.items)
                b.append("PI\t").append(esc(p.id)).append(itemFields(it)).append('\n');
        }
        for (String q : recentSearches)
            b.append("Q\t").append(esc(q)).append('\n');
        for (Map.Entry<String, int[]> e : positions.entrySet())
            b.append("POS\t").append(esc(e.getKey())).append('\t')
             .append(e.getValue()[0]).append('\t').append(e.getValue()[1]).append('\n');
        for (Map.Entry<String, String> e : settings.entrySet())
            b.append("SET\t").append(esc(e.getKey())).append('\t').append(esc(e.getValue())).append('\n');
        return b.toString();
    }

    /**
     * Restaura lo guardado por serialize(). También acepta el formato viejo
     * (sin cabecera, solo líneas de historial tabuladas) de versiones
     * anteriores. Reemplaza todo el contenido; null/vacío deja todo vacío.
     */
    public synchronized void restore(String data) {
        history.clear();
        favorites.clear();
        playlists.clear();
        recentSearches.clear();
        positions.clear();
        settings.clear();
        if (data == null || data.isEmpty()) return;

        String[] lines = data.split("\n", -1);
        if (!lines[0].startsWith("OMEGA-LIBRARY\t")) {
            restoreLegacy(lines);
            return;
        }
        // Formato versionado: se leen las etiquetas conocidas y se ignoran
        // las desconocidas (tolerante si una versión futura agrega campos).
        Map<String, Playlist> byId = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue;
            String[] f = line.split("\t", -1);
            String tag = f[0];
            if ("H".equals(tag) && f.length >= 7 && !f[1].isEmpty()) {
                Entry e = new Entry();
                e.id = unesc(f[1]); e.title = unesc(f[2]);
                e.subtitle = unesc(f[3]); e.thumb = unesc(f[4]);
                e.playedAt = parseLong(f[5], 0);
                e.plays = Math.max(1, (int) parseLong(f[6], 1));
                history.add(e);
            } else if ("F".equals(tag)) {
                OmegaExtractor.Item it = itemFromFields(f, 1);
                if (it != null && !isFavorite(it.id)) favorites.add(it);
            } else if ("P".equals(tag) && f.length >= 3 && !f[1].isEmpty()) {
                Playlist p = new Playlist();
                p.id = unesc(f[1]);
                p.name = cleanName(unesc(f[2]));
                if (!byId.containsKey(p.id)) {
                    byId.put(p.id, p);
                    playlists.add(p);
                }
            } else if ("PI".equals(tag) && f.length >= 3) {
                Playlist p = byId.get(unesc(f[1]));
                OmegaExtractor.Item it = itemFromFields(f, 2);
                if (p != null && it != null) {
                    boolean dup = false;
                    for (OmegaExtractor.Item existing : p.items)
                        if (existing.id.equals(it.id)) { dup = true; break; }
                    if (!dup) p.items.add(it);
                }
            } else if ("Q".equals(tag) && f.length >= 2) {
                String q = unesc(f[1]).trim();
                boolean dup = false;
                for (String existing : recentSearches)
                    if (existing.equalsIgnoreCase(q)) { dup = true; break; }
                if (!q.isEmpty() && !dup && recentSearches.size() < MAX_SEARCHES)
                    recentSearches.add(q);
            } else if ("POS".equals(tag) && f.length >= 4 && !f[1].isEmpty()) {
                int ms = (int) parseLong(f[2], 0);
                int durationMs = Math.max(0, (int) parseLong(f[3], 0));
                if (ms >= MIN_RESUME_MS
                        && !(durationMs > 0 && ms > durationMs * 95L / 100L))
                    positions.put(unesc(f[1]), new int[]{ms, durationMs});
            } else if ("SET".equals(tag) && f.length >= 3 && !f[1].isEmpty()) {
                settings.put(unesc(f[1]), unesc(f[2]));
            }
            // Etiquetas desconocidas o líneas dañadas se ignoran.
        }
        while (history.size() > MAX_HISTORY) history.remove(history.size() - 1);
        sortHistory();
    }

    /** Formato viejo: id \t título \t subtítulo \t portada \t playedAt \t plays. */
    private void restoreLegacy(String[] lines) {
        for (String line : lines) {
            String[] f = line.split("\t", -1);
            if (f.length < 6 || f[0].isEmpty()) continue;
            Entry e = new Entry();
            e.id = f[0]; e.title = f[1]; e.subtitle = f[2]; e.thumb = f[3];
            try { e.playedAt = Long.parseLong(f[4]); } catch (Exception ignored) { }
            try { e.plays = Integer.parseInt(f[5]); } catch (Exception ignored) { e.plays = 1; }
            history.add(e);
        }
        sortHistory();
    }

    // Campos de un Item tras la etiqueta: type,id,browseId,title,subtitle,
    // duration,thumb,section,explicit,live (tabulados y escapados).
    private static String itemFields(OmegaExtractor.Item it) {
        return "\t" + esc(it.type) + "\t" + esc(it.id) + "\t" + esc(it.browseId)
                + "\t" + esc(it.title) + "\t" + esc(it.subtitle) + "\t" + esc(it.duration)
                + "\t" + esc(it.thumb) + "\t" + esc(it.section)
                + "\t" + (it.explicit ? "1" : "0") + "\t" + (it.live ? "1" : "0");
    }

    private static OmegaExtractor.Item itemFromFields(String[] f, int off) {
        if (f.length < off + 10) return null;
        String id = unesc(f[off + 1]);
        if (id.isEmpty()) return null;
        OmegaExtractor.Item it = new OmegaExtractor.Item();
        it.type = unesc(f[off]);
        if (it.type.isEmpty()) it.type = "song";
        it.id = id;
        String browseId = unesc(f[off + 2]);
        it.browseId = browseId.isEmpty() ? null : browseId;
        it.title = unesc(f[off + 3]);
        it.subtitle = unesc(f[off + 4]);
        it.duration = unesc(f[off + 5]);
        it.thumb = unesc(f[off + 6]);
        it.section = unesc(f[off + 7]);
        it.explicit = "1".equals(f[off + 8]);
        it.live = "1".equals(f[off + 9]);
        return it;
    }

    private static long parseLong(String s, long def) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return def; }
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': b.append("\\\\"); break;
                case '\t': b.append("\\t"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                default: b.append(c);
            }
        }
        return b.toString();
    }

    private static String unesc(String s) {
        if (s == null || s.indexOf('\\') < 0) return s == null ? "" : s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 't': b.append('\t'); break;
                    case 'n': b.append('\n'); break;
                    case 'r': b.append('\r'); break;
                    case '\\': b.append('\\'); break;
                    default: b.append(n);
                }
            } else b.append(c);
        }
        return b.toString();
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static OmegaExtractor.Item copyItem(OmegaExtractor.Item it) {
        OmegaExtractor.Item c = new OmegaExtractor.Item();
        c.type = it.type == null || it.type.isEmpty() ? "song" : it.type;
        c.id = it.id;
        c.browseId = it.browseId;
        c.title = nz(it.title);
        c.subtitle = nz(it.subtitle);
        c.duration = nz(it.duration);
        c.thumb = nz(it.thumb);
        c.section = nz(it.section);
        c.explicit = it.explicit;
        c.live = it.live;
        return c;
    }

    private static Playlist copyPlaylist(Playlist p) {
        Playlist c = new Playlist();
        c.id = p.id;
        c.name = p.name;
        for (OmegaExtractor.Item it : p.items) c.items.add(copyItem(it));
        return c;
    }
}
