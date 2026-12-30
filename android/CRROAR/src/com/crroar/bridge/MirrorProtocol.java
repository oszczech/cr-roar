package com.crroar.bridge;

import android.content.Context;

import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Labels and texts for the Mirror JSON-RPC protocol: assets/mirror-protocol.json (from models/), which maps
 * wire enum IDs to clean-room English labels. Unknown values fall back to the enum name, then the number.
 */
final class MirrorProtocol {
    private static JSONObject doc;

    private MirrorProtocol() {}

    static synchronized JSONObject doc(Context c) {
        if (doc == null) {
            try (InputStream in = c.getAssets().open("mirror-protocol.json")) {
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) > 0; ) bo.write(buf, 0, n);
                doc = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
            } catch (Exception e) {
                BLog.log("mirror_protocol_error", "err", String.valueOf(e));
                doc = new JSONObject();
            }
        }
        return doc;
    }

    /** Text of an entry in a {number: {name, text}} table (notification_content, dialog_title, ...). */
    static String text(Context c, String table, int value) {
        JSONObject t = doc(c).optJSONObject(table);
        JSONObject e = t != null ? t.optJSONObject(String.valueOf(value)) : null;
        if (e == null) return value == 0 ? "" : "#" + value;
        return e.optString("text", e.optString("name", "#" + value));
    }

    /** Label of a scan setting value, e.g. scanValue(c, 4, 3) = "Large". */
    static String scanValue(Context c, int key, int value) {
        JSONObject p = doc(c).optJSONObject("scan_params");
        JSONObject k = p != null ? p.optJSONObject(String.valueOf(key)) : null;
        JSONObject v = k != null ? k.optJSONObject("values") : null;
        return v != null ? v.optString(String.valueOf(value), "#" + value) : "#" + value;
    }

    /** Short description of a scan setting value (e.g. "Medium objects (~250 to 500 mm)."), or "". */
    static String scanTip(Context c, int key, int value) {
        JSONObject p = doc(c).optJSONObject("scan_params");
        JSONObject k = p != null ? p.optJSONObject(String.valueOf(key)) : null;
        JSONObject t = k != null ? k.optJSONObject("tips") : null;
        return t != null ? t.optString(String.valueOf(value), "").replace(" \n ", "\n") : "";
    }

    private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("\\{(\\d{1,2})\\}");
    private static final int MAX_ARGS = 16, MAX_ARG_LEN = 256, MAX_OUT_LEN = 2048;

    /**
     * Fills "{0}", "{1}"... from args (dialog TitleArgs/ContentArgs) in a single pass over the template so
     * placeholders inside an argument are never re-expanded, and turns the table's "<br>" into new lines.
     */
    static String format(String text, org.json.JSONArray args) {
        String s = text == null ? "" : text.replace("<br>", "\n");
        if (s.length() > MAX_OUT_LEN) s = s.substring(0, MAX_OUT_LEN);
        if (args == null || args.length() == 0) return s;
        int nArgs = Math.min(args.length(), MAX_ARGS);
        java.util.regex.Matcher m = PLACEHOLDER.matcher(s);
        StringBuffer sb = new StringBuffer(Math.min(s.length() + 64, MAX_OUT_LEN));
        while (m.find()) {
            int idx = Integer.parseInt(m.group(1));
            String rep;
            if (idx >= 0 && idx < nArgs) {
                rep = args.optString(idx);
                if (rep.length() > MAX_ARG_LEN) rep = rep.substring(0, MAX_ARG_LEN);
            } else {
                rep = m.group(0);
            }
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(rep));
            if (sb.length() >= MAX_OUT_LEN) {
                sb.setLength(MAX_OUT_LEN);
                return sb.toString();
            }
        }
        m.appendTail(sb);
        if (sb.length() > MAX_OUT_LEN) sb.setLength(MAX_OUT_LEN);
        return sb.toString();
    }

    /** Extracts active scanner projection mode (IR vs Blue Laser) from paramsSync or pcKeys. */
    static int activeProjection(JSONObject lastParamsSync, JSONObject pcKeys) {
        if (lastParamsSync != null) {
            JSONObject pr = lastParamsSync.optJSONObject("Projection");
            if (pr != null && pr.has("Value")) return pr.optInt("Value", -1);
        }
        if (pcKeys == null) return -1;
        String key = String.valueOf(ScanSetup.K_PROJECTION);
        JSONObject sp = pcKeys.optJSONObject("ScanParams");
        if (sp != null && sp.has(key)) return sp.optInt(key, -1);
        JSONObject ap = pcKeys.optJSONObject("AppliedScanParams");
        if (ap != null && ap.has(key)) return ap.optInt(key, -1);
        return -1;
    }

    /** Caches editable mode-level scan.paramsSync snapshots per projection (Infrared / Blue Laser). */
    static void cacheModeSync(java.util.Map<Integer, JSONObject> byProj, JSONObject dd) {
        if (dd == null) return;
        JSONObject proj = dd.optJSONObject("Projection");
        if (proj != null && ScanSetup.isCacheableModeSync(dd)) {
            int pv = proj.optInt("Value", ScanSetup.PROJ_INFRARED);
            if (pv == ScanSetup.PROJ_INFRARED || pv == ScanSetup.PROJ_BLUE_LASER) byProj.put(pv, dd);
        }
    }
}
