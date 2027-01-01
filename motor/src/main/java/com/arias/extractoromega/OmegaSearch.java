package com.arias.extractoromega;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OmegaSearch — utilidades de búsqueda de extractorOMEGA, Java puro sin
 * Android (el mismo código corre en la app y en el harness JVM de tests).
 *
 * Todo es código propio: reconocimiento de enlaces de YouTube/YouTube
 * Music pegados como texto, normalización, similitud con corrección de
 * consultas mal escritas («mic session janheration» → «Mic Sessions
 * Jahneration»), etiquetas honestas por resultado y ordenación con
 * deduplicación que mantiene las versiones (en vivo/remix/cover) junto a
 * la principal sin ocultarlas ni perder tipos distintos con igual título.
 */
public final class OmegaSearch {

    private OmegaSearch() { }

    // ---------- enlaces pegados ----------

    /** Enlace de YouTube/YouTube Music reconocido en un texto. */
    public static final class Link {
        public String videoId;    // canción/video/short/directo, o null
        public String playlistId; // lista (PL…, OLAK…, RD…, WL…), o null
        public String browseId;   // MPRE…/VL…/UC… para abrir en browse, o null

        public boolean hasVideo() { return videoId != null && !videoId.isEmpty(); }
        public boolean hasPlaylist() { return playlistId != null && !playlistId.isEmpty(); }

        @Override public String toString() {
            return "Link{videoId=" + videoId + ", playlistId=" + playlistId
                    + ", browseId=" + browseId + "}";
        }
    }

    private static final Pattern URL_IN_TEXT = Pattern.compile(
            "(?i)(?:https?://)?(?:www\\.|m\\.|music\\.)?"
            + "(youtube\\.com|youtube-nocookie\\.com|youtu\\.be)"
            + "(/[^\\s<>\"']*)?");
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{6,20}");
    private static final Pattern LIST_ID = Pattern.compile("[A-Za-z0-9_-]{2,64}");
    private static final Pattern BROWSE_ID = Pattern.compile("[A-Za-z0-9_-]{4,80}");

    /**
     * Reconoce un enlace de YouTube/YouTube Music, también pegado entre
     * palabras («mira esto https://youtu.be/… porfa»). Cubre watch?v= en
     * youtube.com y music.youtube.com, youtu.be/, /shorts/, /live/,
     * /embed/, list= (con browseId VL+list), /playlist?list=,
     * music.youtube.com/browse/MPRE…|VL…|UC… y /channel/UC….
     * Devuelve null si el texto no trae un enlace de contenido.
     */
    public static Link parseLink(String text) {
        if (text == null) return null;
        Matcher m = URL_IN_TEXT.matcher(text);
        if (!m.find()) return null;
        String host = m.group(1).toLowerCase();
        String rest = m.group(2) == null ? "" : m.group(2);
        // Quita puntuación de cierre pegada al enlace en una frase.
        while (!rest.isEmpty() && ").,;:!?]}»".indexOf(rest.charAt(rest.length() - 1)) >= 0)
            rest = rest.substring(0, rest.length() - 1);

        String path = rest;
        String query = "";
        int q = rest.indexOf('?');
        if (q >= 0) { path = rest.substring(0, q); query = rest.substring(q + 1); }
        int hash = query.indexOf('#');
        if (hash >= 0) query = query.substring(0, hash);
        Map<String, String> params = parseQuery(query);

        Link link = new Link();
        String[] seg = path.split("/");
        // seg[0] es "" por la barra inicial.
        if ("youtu.be".equals(host)) {
            if (seg.length > 1) link.videoId = validVideoId(seg[1]);
        } else if (seg.length > 1) {
            String head = seg[1].toLowerCase();
            if ("watch".equals(head)) {
                link.videoId = validVideoId(params.get("v"));
            } else if ("shorts".equals(head) || "live".equals(head)
                    || "embed".equals(head) || "v".equals(head)) {
                if (seg.length > 2) link.videoId = validVideoId(seg[2]);
            } else if ("playlist".equals(head)) {
                // list= se recoge abajo.
            } else if ("browse".equals(head)) {
                if (seg.length > 2 && BROWSE_ID.matcher(seg[2]).matches())
                    link.browseId = seg[2];
            } else if ("channel".equals(head)) {
                if (seg.length > 2 && BROWSE_ID.matcher(seg[2]).matches())
                    link.browseId = seg[2];
            }
        }

        String list = params.get("list");
        if (list != null && LIST_ID.matcher(list).matches()) link.playlistId = list;

        if (link.browseId != null && link.browseId.startsWith("VL")
                && link.browseId.length() > 2 && link.playlistId == null)
            link.playlistId = link.browseId.substring(2);
        if (link.playlistId != null && link.browseId == null)
            link.browseId = link.playlistId.startsWith("VL")
                    ? link.playlistId : "VL" + link.playlistId;

        if (!link.hasVideo() && !link.hasPlaylist() && link.browseId == null) return null;
        return link;
    }

    private static String validVideoId(String s) {
        return s != null && VIDEO_ID.matcher(s).matches() ? s : null;
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) return out;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) out.put(pair.substring(0, eq), pair.substring(eq + 1));
        }
        return out;
    }

    // ---------- normalización y similitud ----------

    /**
     * Minúsculas, sin acentos, puntuación convertida en espacio y espacios
     * simples: «  Mic   SESIÓN! » → «mic sesion». Base de toda comparación.
     */
    public static String normalize(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD)
                .replaceAll("\\p{Mn}+", "")
                .toLowerCase();
        StringBuilder b = new StringBuilder(n.length());
        boolean lastSpace = true; // también recorta el inicio
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                b.append(c);
                lastSpace = false;
            } else if (!lastSpace) {
                b.append(' ');
                lastSpace = true;
            }
        }
        int len = b.length();
        if (len > 0 && b.charAt(len - 1) == ' ') b.setLength(len - 1);
        return b.toString();
    }

    private static List<String> tokens(String normalized) {
        List<String> out = new ArrayList<>();
        if (normalized == null || normalized.isEmpty()) return out;
        for (String t : normalized.split(" ")) if (!t.isEmpty()) out.add(t);
        return out;
    }

    /** Distancia de Levenshtein clásica (con tope de longitud por seguridad). */
    static int levenshtein(String a, String b) {
        if (a.length() > 256) a = a.substring(0, 256);
        if (b.length() > 256) b = b.substring(0, 256);
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev; prev = cur; cur = tmp;
        }
        return prev[b.length()];
    }

    private static double levSimilarity(String a, String b) {
        if (a.isEmpty() && b.isEmpty()) return 1.0;
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        return 1.0 - (double) levenshtein(a, b) / Math.max(a.length(), b.length());
    }

    /**
     * Similitud 0..1 entre dos textos: mezcla coincidencia de palabras
     * (cada palabra contra su mejor pareja, en ambos sentidos, así el orden
     * importa poco pero sobrar/faltar palabras penaliza) con Levenshtein de
     * la cadena completa (así una letra cambiada penaliza poco).
     */
    public static double similarity(String a, String b) {
        String na = normalize(a), nb = normalize(b);
        if (na.equals(nb)) return na.isEmpty() ? 0.0 : 1.0;
        if (na.isEmpty() || nb.isEmpty()) return 0.0;
        List<String> ta = tokens(na), tb = tokens(nb);
        double tokenScore = (bestTokenAverage(ta, tb) + bestTokenAverage(tb, ta)) / 2.0;
        double whole = levSimilarity(na, nb);
        double sim = 0.55 * tokenScore + 0.45 * whole;
        return Math.max(0.0, Math.min(1.0, sim));
    }

    private static double bestTokenAverage(List<String> from, List<String> to) {
        if (from.isEmpty() || to.isEmpty()) return 0.0;
        double sum = 0;
        for (String t : from) {
            double best = 0;
            for (String u : to) best = Math.max(best, levSimilarity(t, u));
            sum += best;
        }
        return sum / from.size();
    }

    /**
     * Corrección sugerida para una consulta mal escrita, o null si la
     * consulta ya coincide bien o ningún candidato es claramente el
     * buscado. Ejemplo: «mic session janheration» con candidatos
     * [«Mic Sessions Jahneration», «Jahneration»] devuelve el primero.
     * Nunca corrige una consulta exacta, ni una cuyas palabras ya aparecen
     * tal cual en el candidato (buscar «mic sessions» no se «corrige» a
     * «Mic Sessions Jahneration»: eso es completar, no corregir).
     */
    public static String correctionFor(String query, List<String> candidates) {
        String q = normalize(query);
        if (q.isEmpty() || candidates == null || candidates.isEmpty()) return null;
        List<String> qTokens = tokens(q);
        Set<String> seen = new HashSet<>();
        String best = null;
        double bestSim = 0;
        for (String cand : candidates) {
            if (cand == null) continue;
            String c = normalize(cand);
            if (c.isEmpty() || !seen.add(c)) continue;
            if (c.equals(q)) return null; // consulta exacta: no se corrige
            List<String> cTokens = tokens(c);
            // Todas las palabras de la consulta ya están bien escritas en el
            // candidato (o al revés): no hay error que corregir.
            if (cTokens.containsAll(qTokens) || qTokens.containsAll(cTokens)) continue;
            double sim = similarity(q, c);
            if (sim > bestSim) { bestSim = sim; best = cand.trim(); }
        }
        if (best == null || bestSim < 0.74) return null;
        // Además debe haber al menos una palabra casi igual: evita
        // «correcciones» por pura estructura parecida.
        boolean nearToken = false;
        for (String t : qTokens)
            for (String u : tokens(normalize(best)))
                if (levSimilarity(t, u) >= 0.75) nearToken = true;
        return nearToken ? best : null;
    }

    // ---------- artista y etiquetas ----------

    private static final Set<String> TYPE_WORDS = new HashSet<>();
    static {
        Collections.addAll(TYPE_WORDS, "cancion", "song", "video", "album",
                "playlist", "podcast", "episodio", "episode", "artista",
                "artist", "en vivo", "live", "single", "sencillo", "ep");
    }

    /**
     * Artista/autor de un resultado a partir de su subtítulo
     * («Canción • Jahneration • 3:12» → «Jahneration»). Para un artista el
     * artista es su propio título. Devuelve "" si no se puede saber.
     */
    public static String artistOf(OmegaExtractor.Item it) {
        if (it == null) return "";
        if ("artist".equals(it.type)) return it.title == null ? "" : it.title.trim();
        String sub = it.subtitle == null ? "" : it.subtitle;
        for (String part : sub.split("[•·|]")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            String np = normalize(p);
            if (TYPE_WORDS.contains(np)) continue;
            if (np.matches("[0-9]{1,2} [0-9]{2}( [0-9]{2})?")) continue; // duración
            if (np.matches("(19|20)[0-9]{2}")) continue;                   // año
            if (np.contains("vistas") || np.contains("views")
                    || np.contains("suscriptores") || np.contains("subscribers")
                    || np.contains("canciones") || np.contains("songs")
                    || np.contains("reproducciones") || np.startsWith("hace ")
                    || np.equals("e") || np.equals("explicit")) continue;
            return p;
        }
        return "";
    }

    /**
     * Etiqueta corta y honesta para un resultado: «En vivo», «Remix»,
     * «Cover», «Oficial» o "" si no hay señal suficiente.
     *
     * Criterio: En vivo/Remix/Cover solo con marca explícita (bandera live
     * o palabras en título/subtítulo; una «versión acústica» a secas NO es
     * Cover, porque el propio artista suele publicarla). «Oficial» solo
     * con señal honesta: official/oficial/VEVO/Topic en título o
     * subtítulo, o una canción de catálogo (type song sin marcas de
     * cover/live/remix: en YouTube Music eso es la pista entregada por el
     * sello/artista, no una subida cualquiera). Un video sin esas señales
     * no se etiqueta Oficial aunque lo parezca.
     */
    public static String labelFor(OmegaExtractor.Item it) {
        if (it == null) return "";
        String title = normalize(it.title);
        String sub = normalize(it.subtitle);
        String all = title + " " + sub;
        List<String> words = tokens(all);

        if (it.live || all.contains("en vivo") || all.contains("en directo")
                || all.contains("live at") || all.contains("live from")
                || all.contains("live session") || all.contains("live performance")
                || all.contains("live version") || all.contains("version en vivo")
                || title.endsWith(" live") || title.contains("live)"))
            return "En vivo";
        if (words.contains("remix") || words.contains("rmx")) return "Remix";
        if (words.contains("cover") || words.contains("tributo")
                || words.contains("tribute") || all.contains("homenaje a"))
            return "Cover";
        if (words.contains("official") || words.contains("oficial")
                || all.contains("vevo") || words.contains("topic"))
            return "Oficial";
        if ("song".equals(it.type)) return "Oficial";
        return "";
    }

    private static boolean isVersion(OmegaExtractor.Item it) {
        String label = labelFor(it);
        return "En vivo".equals(label) || "Remix".equals(label) || "Cover".equals(label);
    }

    /** Título sin la coletilla de versión: «Mic Sessions (En vivo)» → «mic sessions». */
    static String baseTitle(String title) {
        // Primero sobre el título crudo: fuera coletillas entre paréntesis
        // o corchetes y la coletilla tras guion si marca versión.
        String raw = title == null ? "" : title;
        raw = raw.replaceAll("\\([^)]*\\)", " ").replaceAll("\\[[^\\]]*\\]", " ");
        int dash = Math.max(raw.lastIndexOf(" - "), raw.lastIndexOf(" – "));
        if (dash > 0 && hasVersionWord(normalize(raw.substring(dash + 3))))
            raw = raw.substring(0, dash);
        String t = normalize(raw);
        String[] markers = {" en vivo", " en directo", " live", " remix",
                " rmx", " cover", " oficial", " official", " acustica",
                " acoustic", " tributo", " tribute"};
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String mk : markers) {
                if (t.endsWith(mk) && t.length() > mk.length()) {
                    t = t.substring(0, t.length() - mk.length()).trim();
                    changed = true;
                }
            }
        }
        return t.replaceAll(" +", " ").trim();
    }

    private static boolean hasVersionWord(String normalizedTail) {
        List<String> w = tokens(normalizedTail);
        return w.contains("live") || w.contains("remix") || w.contains("cover")
                || w.contains("oficial") || w.contains("official")
                || normalizedTail.contains("en vivo");
    }

    // ---------- ordenación y deduplicación ----------

    private static double typeBonus(String type) {
        if ("song".equals(type)) return 0.02;
        if ("album".equals(type) || "artist".equals(type)) return 0.015;
        if ("video".equals(type)) return 0.01;
        return 0.0;
    }

    /** Puntaje de un resultado para la consulta ya normalizada. */
    static double score(String q, OmegaExtractor.Item it) {
        if (q.isEmpty()) return 0;
        String title = normalize(it.title);
        String artist = normalize(artistOf(it));
        String combined = (title + " " + artist).trim();
        String combinedRev = (artist + " " + title).trim();
        double s;
        if (q.equals(combined) || q.equals(combinedRev)) s = 2.05;
        else if (q.equals(title)) s = 2.0;
        else if (!artist.isEmpty() && q.equals(artist)) s = 1.9;
        else {
            s = Math.max(similarity(q, combined), similarity(q, combinedRev));
            s = Math.max(s, similarity(q, title) * 0.95);
            if (!artist.isEmpty()) s = Math.max(s, similarity(q, artist) * 0.9);
            List<String> qTokens = tokens(q);
            List<String> cTokens = tokens(combined);
            if (!qTokens.isEmpty() && cTokens.containsAll(qTokens)) s += 0.25;
            if (title.startsWith(q)) s += 0.1;
        }
        return s + typeBonus(it.type);
    }

    private static int richness(OmegaExtractor.Item it) {
        int r = 0;
        if (it.thumb != null && !it.thumb.isEmpty()) r += 2;
        if (it.duration != null && !it.duration.isEmpty()) r += 1;
        if (it.subtitle != null && !it.subtitle.isEmpty()) r += 1;
        return r;
    }

    /**
     * Ordena por relevancia (coincidencia exacta de título/artista primero,
     * luego similitud) y deduplica por clave y por
     * tipo+título+artista conservando el mejor ejemplar. Las versiones
     * (en vivo/remix/cover) quedan junto a la principal sin ocultarse, y
     * tipos distintos con el mismo título (álbum vs canción) se conservan
     * ambos. No muta la lista recibida.
     */
    public static List<OmegaExtractor.Item> rankAndDedupe(
            String query, List<OmegaExtractor.Item> items) {
        List<OmegaExtractor.Item> out = new ArrayList<>();
        if (items == null || items.isEmpty()) return out;
        String q = normalize(query);

        // Dedupe: por key() y por tipo+título+artista, quedándose con el
        // de mayor puntaje (y, a igualdad, el más completo).
        Map<String, OmegaExtractor.Item> byKey = new LinkedHashMap<>();
        Map<String, Double> scoreByKey = new LinkedHashMap<>();
        Map<String, Integer> indexByKey = new LinkedHashMap<>();
        int index = 0;
        for (OmegaExtractor.Item it : items) {
            if (it == null || it.type == null) { index++; continue; }
            String dedupeKey = it.type + "|" + normalize(it.title)
                    + "|" + normalize(artistOf(it));
            String key = it.key();
            double s = score(q, it);
            String existingKey = null;
            if (byKey.containsKey(key)) existingKey = key;
            else {
                for (Map.Entry<String, OmegaExtractor.Item> e : byKey.entrySet()) {
                    OmegaExtractor.Item other = e.getValue();
                    String otherDedupe = other.type + "|" + normalize(other.title)
                            + "|" + normalize(artistOf(other));
                    if (otherDedupe.equals(dedupeKey)) { existingKey = e.getKey(); break; }
                }
            }
            if (existingKey == null) {
                byKey.put(key, it);
                scoreByKey.put(key, s);
                indexByKey.put(key, index);
            } else {
                OmegaExtractor.Item old = byKey.get(existingKey);
                double oldScore = scoreByKey.get(existingKey);
                boolean better = s > oldScore + 0.0001
                        || (Math.abs(s - oldScore) <= 0.0001
                            && richness(it) > richness(old));
                if (better) {
                    byKey.remove(existingKey);
                    scoreByKey.remove(existingKey);
                    indexByKey.remove(existingKey);
                    byKey.put(key, it);
                    scoreByKey.put(key, s);
                    indexByKey.put(key, index);
                }
            }
            index++;
        }
        out.addAll(byKey.values());
        if (q.isEmpty()) return out; // sin consulta: orden original dedupado

        // Agrupa versiones con su principal (mismo título base y artista;
        // artista vacío en un lado no rompe el grupo).
        final Map<OmegaExtractor.Item, String> groupOf = new LinkedHashMap<>();
        final Map<String, Double> groupScore = new LinkedHashMap<>();
        final Map<OmegaExtractor.Item, Double> scores = new LinkedHashMap<>();
        final Map<OmegaExtractor.Item, Integer> indexes = new LinkedHashMap<>();
        boolean queryWantsVersion = hasVersionWord(q);
        for (OmegaExtractor.Item it : out) {
            double s = score(q, it);
            scores.put(it, s);
            indexes.put(it, indexByKey.get(it.key()));
            String artist = normalize(artistOf(it));
            String group = baseTitle(it.title) + "|" + artist;
            groupOf.put(it, group);
            Double g = groupScore.get(group);
            if (g == null || s > g) groupScore.put(group, s);
        }
        // Un grupo sin artista se pega al grupo con artista del mismo
        // título base si existe (p. ej. video sin autor en el subtítulo).
        for (OmegaExtractor.Item it : out) {
            String group = groupOf.get(it);
            if (group.endsWith("|")) {
                String base = group.substring(0, group.length() - 1);
                for (String other : groupScore.keySet()) {
                    if (other.startsWith(base + "|") && !other.equals(group)) {
                        groupOf.put(it, other);
                        double s = scores.get(it);
                        if (s > groupScore.get(other)) groupScore.put(other, s);
                        break;
                    }
                }
            }
        }

        Collections.sort(out, new Comparator<OmegaExtractor.Item>() {
            public int compare(OmegaExtractor.Item a, OmegaExtractor.Item b) {
                String ga = groupOf.get(a), gb = groupOf.get(b);
                double gsa = groupScore.get(ga), gsb = groupScore.get(gb);
                if (Math.abs(gsa - gsb) > 0.0001) return Double.compare(gsb, gsa);
                int byGroup = ga.compareTo(gb); // mantiene cada grupo junto
                if (byGroup != 0) return byGroup;
                double ea = scores.get(a) - (isVersion(a) && !queryWantsVersion ? 0.03 : 0);
                double eb = scores.get(b) - (isVersion(b) && !queryWantsVersion ? 0.03 : 0);
                if (Math.abs(ea - eb) > 0.0001) return Double.compare(eb, ea);
                return Integer.compare(indexes.get(a), indexes.get(b));
            }
        });
        return out;
    }
}
