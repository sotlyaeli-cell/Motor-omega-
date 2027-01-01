package com.arias.extractoromega;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Descifrado de firma SIN ejecutar JavaScript: parser propio de las
 * operaciones clásicas del reproductor web (reverse / splice / swap,
 * y slice como variante). Busca en el texto del player una función
 * que haga split("") ... join("") llamando métodos de un objeto
 * ayudante, clasifica cada método por su cuerpo y aplica la secuencia
 * en Java puro.
 *
 * Honestidad: el player actual viene muy ofuscado y puede no traer
 * esta forma reconocible; si no se reconoce con seguridad se devuelve
 * null y el extractor lo dice («requiere descifrado») en vez de
 * inventar una firma. No se ejecuta JS remoto arbitrario y no hay
 * código copiado de NewPipe/yt-dlp: es un parser de operaciones
 * elementales escrito para extractorOMEGA, probado con fixtures
 * sintéticos en tests/OmegaReinforcementTest.java.
 */
public final class OmegaSignature {
    private OmegaSignature() { }

    /** Una operación elemental sobre la lista de caracteres. */
    public static final class Op {
        public final String kind; // reverse | splice | swap | slice
        public final int arg;
        Op(String kind, int arg) { this.kind = kind; this.arg = arg; }
        @Override public String toString() { return kind + "(" + arg + ")"; }
    }

    private static final Pattern SPLIT_JOIN = Pattern.compile(
            "([A-Za-z_$][A-Za-z0-9_$]*)\\s*=\\s*\\1\\.split\\((?:\"\"|'')\\)"
                    + "([\\s\\S]{0,2000}?)return\\s+\\1\\.join\\((?:\"\"|'')\\)");
    private static final Pattern CALL = Pattern.compile(
            "([A-Za-z_$][A-Za-z0-9_$]*)\\.([A-Za-z_$][A-Za-z0-9_$]*)"
                    + "\\(\\s*[A-Za-z_$][A-Za-z0-9_$]*\\s*(?:,\\s*(-?\\d+)\\s*)?\\)");

    /**
     * Extrae la secuencia de operaciones del texto del player, o null
     * si no se reconoce de forma segura (sin llamadas, objeto ayudante
     * no encontrado o algún método sin clasificar).
     */
    public static List<Op> parseOps(String playerJs) {
        if (playerJs == null || playerJs.isEmpty()) return null;
        Matcher fn = SPLIT_JOIN.matcher(playerJs);
        while (fn.find()) {
            String body = fn.group(2);
            List<String[]> calls = new ArrayList<>();
            Matcher cm = CALL.matcher(body);
            String helper = null;
            boolean consistent = true;
            while (cm.find()) {
                if (helper == null) helper = cm.group(1);
                else if (!helper.equals(cm.group(1))) { consistent = false; break; }
                calls.add(new String[]{cm.group(2),
                        cm.group(3) == null ? "0" : cm.group(3)});
            }
            if (!consistent || calls.isEmpty() || helper == null) continue;
            Map<String, String> methods = helperMethods(playerJs, helper);
            if (methods.isEmpty()) continue;
            List<Op> ops = new ArrayList<>();
            boolean ok = true;
            for (String[] call : calls) {
                String methodBody = methods.get(call[0]);
                String kind = methodBody == null ? null : classify(methodBody);
                if (kind == null) { ok = false; break; }
                int arg;
                try { arg = Integer.parseInt(call[1]); }
                catch (Exception e) { ok = false; break; }
                ops.add(new Op(kind, arg));
            }
            if (ok && !ops.isEmpty()) return ops;
        }
        return null;
    }

    /** Métodos del objeto ayudante: nombre -> cuerpo (aproximado, sin anidar). */
    private static Map<String, String> helperMethods(String js, String helper) {
        Map<String, String> out = new LinkedHashMap<>();
        Pattern objPat = Pattern.compile(
                "(?:var\\s+)?" + Pattern.quote(helper) + "\\s*=\\s*\\{");
        Matcher om = objPat.matcher(js);
        if (!om.find()) return out;
        int start = om.end();
        int depth = 1;
        int i = start;
        while (i < js.length() && depth > 0) {
            char c = js.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') depth--;
            i++;
        }
        if (depth != 0) return out;
        String objBody = js.substring(start, i - 1);
        Pattern methodPat = Pattern.compile(
                "([A-Za-z_$][A-Za-z0-9_$]*)\\s*:\\s*function\\s*\\([^)]*\\)\\s*\\{");
        Matcher mm = methodPat.matcher(objBody);
        while (mm.find()) {
            int bodyStart = mm.end();
            int d = 1;
            int j = bodyStart;
            while (j < objBody.length() && d > 0) {
                char c = objBody.charAt(j);
                if (c == '{') d++;
                else if (c == '}') d--;
                j++;
            }
            if (d == 0) out.put(mm.group(1), objBody.substring(bodyStart, j - 1));
        }
        return out;
    }

    /** Clasifica un método ayudante por lo que hace su cuerpo. */
    static String classify(String body) {
        if (body == null) return null;
        String b = body.replaceAll("\\s+", "");
        if (b.contains(".reverse()")) return "reverse";
        if (b.contains(".splice(0,")) return "splice";
        if (b.contains(".slice(")) return "slice";
        // swap: guarda a[0], pone a[b%a.length] en 0 y el guardado en b
        if (b.contains("[0]") && b.contains("%") && b.contains(".length"))
            return "swap";
        return null;
    }

    /** Aplica las operaciones a la firma cifrada. */
    public static String applyOps(String signature, List<Op> ops) {
        if (signature == null || ops == null) return null;
        List<Character> a = new ArrayList<>();
        for (int i = 0; i < signature.length(); i++) a.add(signature.charAt(i));
        for (Op op : ops) {
            if (a.isEmpty()) break;
            if ("reverse".equals(op.kind)) {
                java.util.Collections.reverse(a);
            } else if ("splice".equals(op.kind)) {
                int n = Math.min(Math.max(op.arg, 0), a.size());
                for (int i = 0; i < n; i++) a.remove(0);
            } else if ("slice".equals(op.kind)) {
                int n = Math.min(Math.max(op.arg, 0), a.size());
                a = new ArrayList<>(a.subList(n, a.size()));
            } else if ("swap".equals(op.kind)) {
                int idx = ((op.arg % a.size()) + a.size()) % a.size();
                Character tmp = a.get(0);
                a.set(0, a.get(idx));
                a.set(idx, tmp);
            } else {
                return null;
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Character c : a) sb.append(c.charValue());
        return sb.toString();
    }

    /**
     * Descifra con el texto del player si la forma se reconoce;
     * null si no (el llamador debe decirlo, no fingirlo).
     */
    public static String decipherWithPlayerJs(String signature, String playerJs) {
        List<Op> ops = parseOps(playerJs);
        if (ops == null) return null;
        return applyOps(signature, ops);
    }
}
