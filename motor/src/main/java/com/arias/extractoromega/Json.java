package com.arias.extractoromega;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parser JSON mínimo escrito para extractorOMEGA (sin dependencias).
 * Valores: Map<String,Object>, List<Object>, String, Double, Boolean, null.
 * Así el mismo código corre en Android y en el harness JVM de pruebas.
 */
public final class Json {
    private final String s;
    private int i;

    private Json(String s) { this.s = s; }

    public static Object parse(String text) {
        Json j = new Json(text);
        j.ws();
        Object v = j.value();
        j.ws();
        return v;
    }

    private void ws() {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') i++;
            else break;
        }
    }

    private Object value() {
        if (i >= s.length()) return null;
        char c = s.charAt(i);
        switch (c) {
            case '{': return object();
            case '[': return array();
            case '"': return string();
            case 't': expect("true"); return Boolean.TRUE;
            case 'f': expect("false"); return Boolean.FALSE;
            case 'n': expect("null"); return null;
            default: return number();
        }
    }

    private void expect(String lit) {
        if (s.startsWith(lit, i)) i += lit.length();
        else throw new IllegalArgumentException("JSON inválido en " + i);
    }

    private Map<String, Object> object() {
        Map<String, Object> m = new LinkedHashMap<>();
        i++; ws();
        if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
        while (true) {
            ws();
            String k = string();
            ws();
            if (i < s.length() && s.charAt(i) == ':') i++;
            ws();
            m.put(k, value());
            ws();
            if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
            if (i < s.length() && s.charAt(i) == '}') { i++; break; }
            break;
        }
        return m;
    }

    private List<Object> array() {
        List<Object> l = new ArrayList<>();
        i++; ws();
        if (i < s.length() && s.charAt(i) == ']') { i++; return l; }
        while (true) {
            ws();
            l.add(value());
            ws();
            if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
            if (i < s.length() && s.charAt(i) == ']') { i++; break; }
            break;
        }
        return l;
    }

    private String string() {
        StringBuilder b = new StringBuilder();
        i++; // comilla inicial
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') break;
            if (c == '\\' && i < s.length()) {
                char e = s.charAt(i++);
                switch (e) {
                    case '"': b.append('"'); break;
                    case '\\': b.append('\\'); break;
                    case '/': b.append('/'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'n': b.append('\n'); break;
                    case 'r': b.append('\r'); break;
                    case 't': b.append('\t'); break;
                    case 'u':
                        if (i + 4 <= s.length()) {
                            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                        }
                        break;
                    default: b.append(e); break;
                }
            } else b.append(c);
        }
        return b.toString();
    }

    private Double number() {
        int start = i;
        while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
        try { return Double.parseDouble(s.substring(start, i)); }
        catch (Exception e) { return 0.0; }
    }

    // ---- helpers de acceso ----
    @SuppressWarnings("unchecked")
    public static Map<String, Object> obj(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> arr(Object o) {
        return o instanceof List ? (List<Object>) o : null;
    }

    public static Object get(Object o, String key) {
        Map<String, Object> m = obj(o);
        return m == null ? null : m.get(key);
    }

    /** Navega claves anidadas; devuelve null si algo falta. */
    public static Object path(Object o, String... keys) {
        Object cur = o;
        for (String k : keys) {
            cur = get(cur, k);
            if (cur == null) return null;
        }
        return cur;
    }

    public static String str(Object o) {
        return o instanceof String ? (String) o : null;
    }

    public static String str(Object o, String key) {
        return str(get(o, key));
    }

    /** Recoge en orden de documento todos los valores de una clave. */
    public static void findAll(Object o, String key, List<Object> out) {
        if (o instanceof Map) {
            Map<String, Object> m = obj(o);
            if (m.containsKey(key)) out.add(m.get(key));
            for (Object v : m.values()) findAll(v, key, out);
        } else if (o instanceof List) {
            for (Object v : arr(o)) findAll(v, key, out);
        }
    }

    public static Object findFirst(Object o, String key) {
        List<Object> out = new ArrayList<>();
        findAll(o, key, out);
        return out.isEmpty() ? null : out.get(0);
    }

    /** Texto de un nodo {runs:[{text:...}]} o {simpleText:...}. */
    public static String runsText(Object node) {
        if (node == null) return "";
        String simple = str(node, "simpleText");
        if (simple != null) return simple;
        List<Object> runs = arr(get(node, "runs"));
        if (runs == null) return "";
        StringBuilder b = new StringBuilder();
        for (Object r : runs) {
            String t = str(r, "text");
            if (t != null) b.append(t);
        }
        return b.toString();
    }

    /** Serializa un valor ya parseado (Map/List/String/Number/Boolean/null). */
    public static String stringify(Object o) {
        if (o == null) return "null";
        if (o instanceof String) return "\"" + esc((String) o) + "\"";
        if (o instanceof Boolean) return o.toString();
        if (o instanceof Number) {
            double d = ((Number) o).doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 1e15) return Long.toString((long) d);
            return Double.toString(d);
        }
        if (o instanceof List) {
            StringBuilder b = new StringBuilder("[");
            boolean first = true;
            for (Object v : arr(o)) {
                if (!first) b.append(',');
                first = false;
                b.append(stringify(v));
            }
            return b.append(']').toString();
        }
        if (o instanceof Map) {
            StringBuilder b = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Object> e : obj(o).entrySet()) {
                if (!first) b.append(',');
                first = false;
                b.append('"').append(esc(e.getKey())).append("\":").append(stringify(e.getValue()));
            }
            return b.append('}').toString();
        }
        return "\"" + esc(String.valueOf(o)) + "\"";
    }

    public static String esc(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.toString();
    }
}
