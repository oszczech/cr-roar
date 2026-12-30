package com.crroar.bridge;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UnsupportedEncodingException;
import java.io.Writer;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The log in forms someone can post in a public GitHub issue, with private values removed:
 * - the digest: the scanner setup and the newest lines that matter, small enough to ride in the device report's
 *   pre-filled link (GitHub refuses links much over 6,000 characters);
 * - the archive: the whole log (bridge.jsonl and the one before it), crash records, a scanners.json override
 *   and a readable summary, zipped, for attaching to the issue.
 *
 * Removed: scanner and bridge serial numbers, Wi-Fi network names, passwords, MAC addresses and IP addresses.
 * IP addresses become ip1, ip2, ... (the same address gets the same name throughout one export), so the log
 * still shows which connections came from the same PC.
 */
final class LogExport {
    private LogExport() {}

    /** Keys whose whole value is private (including prefixed/suffixed secret/SSID/serial/MAC names, excluding *_len/*_length, vs_sn, and rssi*). */
    private static final String KEYS =
            "(?:[A-Za-z0-9_]*(?:passphrase|password|secret|token|cookie|apikey|api_key|credential|authorization|serial|bssid|(?!(?-i:(?<=[Rr])ssiD)|(?-i:(?<=r)ssid(?:bm|elta|iff|ata|rop))|(?-i:(?<=R)SSID(?:BM|ELTA|IFF|ATA|ROP)))ssid|client_list)[A-Za-z0-9_]*|(?!vs_sn\\b)(?:[A-Za-z0-9_]+_)?(?:sn|mac)|SubDeviceSN)(?<!_len)(?<!_length)";
    static final Pattern PRIVATE_KEY_EXACT = Pattern.compile("(?i)^(?:" + KEYS + ")$");
    /** In the dashboard's "key=value" lines: the value runs to the next " key=" or the end of the line (DOTALL covers embedded newlines). */
    static final Pattern PRIVATE_KV = Pattern.compile(
            "(?is)\\b(" + KEYS + ")=(.*?)(?=\\s[A-Za-z_][A-Za-z0-9_]*=|$)");
    /** Embedded key=value inside a JSON string payload (stops before quote/backslash/brace/comma so JSON stays intact). */
    private static final Pattern PRIVATE_KV_IN_JSON = Pattern.compile(
            "(?is)\\b(" + KEYS + ")=([^\"\\\\,}\\r\\n]*?)(?=\\s[A-Za-z_][A-Za-z0-9_]*=|[\"\\\\,}\\r\\n]|$)");
    /** In bridge.jsonl's JSON lines: a string, JSON array, or bare value (tolerates whitespace around ':'). */
    private static final Pattern PRIVATE_JSON = Pattern.compile(
            "(?is)\"(" + KEYS + ")\"\\s*:\\s*(\"(?:[^\"\\\\]|\\\\.)*\"|\\[[^\\]]*\\]|[^,}\\s]*)");
    /** Nested escaped JSON strings inside log payloads (e.g. "msg":"{\"password\":\"...\"}"). */
    private static final Pattern PRIVATE_ESCAPED_JSON = Pattern.compile(
            "(?is)\\\\\"(" + KEYS + ")\\\\\"\\s*:\\s*(\\\\\"(?:[^\"\\\\]|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\]|\\\\[^\"\\\\])*\\\\\"|\\[[^\\]]*\\]|[^,}\\\\\\s]+)");
    /** RTSP URLs: strip userinfo credentials and non-IP hostnames while keeping ipN:port and path/profile. */
    static final Pattern RTSP_USERINFO = Pattern.compile("(?i)rtsp://[^/\\s\"'\\\\]+@[^/\\s\"'\\\\]+");
    static final Pattern RTSP_HOSTNAME = Pattern.compile(
            "(?i)rtsp://(?!(?:ip\\d+|\\[ip\\d+\\]|\\[::1\\]|127\\.(?:\\d{1,3}\\.){2}\\d{1,3}|0\\.0\\.0\\.0|localhost|\\(host\\))(?:[/\\s\"'\\\\:]|$))([^/\\s\"'\\\\:]+)");
    /** Non-IP hostnames logged under host=... or "host":"..." or \"host\":\"...\" (IPs are handled separately as ip1, ip2...). */
    static final Pattern HOST_KV = Pattern.compile("(?i)\\b(host)=([^\\s\"',}\\\\]+)");
    private static final Pattern HOST_JSON = Pattern.compile("(?i)\"(host)\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern HOST_ESCAPED_JSON = Pattern.compile("(?i)\\\\\"(host)\\\\\"\\s*:\\s*\\\\\"([^\"\\\\]+)\\\\\"");
    /** DNS / socket exception messages carrying LAN hostnames (e.g. Unable to resolve host "pc.local"). */
    private static final Pattern EXC_RESOLVE_HOST = Pattern.compile(
            "(?i)(Unable to resolve host\\s+\\\\?\")([^\"\\\\]+)(\\\\?\")");
    private static final Pattern EXC_CONNECT_HOST = Pattern.compile(
            "(?i)(failed to connect to\\s+)([A-Za-z0-9][A-Za-z0-9._-]*\\.[A-Za-z0-9._-]+|[A-Za-z0-9][A-Za-z0-9_-]{1,})(?=/|\\s|\\(|:|\"|\\\\|$)");
    private static final Pattern EXC_UNKNOWN_HOST = Pattern.compile(
            "(?i)(UnknownHostException:\\s+)(?!Unable\\b|No\\b|Invalid\\b|null\\b|host\\d+\\b|ip\\d+\\b|localhost\\b)([A-Za-z0-9][A-Za-z0-9._-]+)(?=:|$|\\s|\"|\\\\)");
    static final Pattern MAC = Pattern.compile("(?i)\\b(?:[0-9a-f]{2}[-:]){5}[0-9a-f]{2}\\b");
    private static final String IPV4_PART = "(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}";
    static final Pattern IPV4 = Pattern.compile("\\b" + IPV4_PART + "\\b");
    /** Four or more colon-separated hex groups, IPv4-embedded IPv6, or any "::" form (with optional %zone and :port boundary). */
    static final Pattern IPV6 = Pattern.compile("(?i)(?<![\\w:])(?:"
            + "(?:[0-9a-f]{1,4}:){3,7}[0-9a-f]{1,4}"
            + "|(?:[0-9a-f]{1,4}:){6}" + IPV4_PART
            + "|(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4})*)?::(?:(?:[0-9a-f]{1,4}:)*" + IPV4_PART
            + "|(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4})*)?)"
            + ")(?:%[A-Za-z0-9._-]+)?(?=(?::\\d{1,5}(?![\\w:]))|(?![\\w:]))");

    /** Replaces private values in one line. `ips` keeps the names given so far (address -> ipN). */
    static String redact(String line, Map<String, String> ips) {
        if (line == null) return "";
        if (ips == null) ips = new LinkedHashMap<>();
        String trimmed = line.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            String structured = tryRedactJsonCompact(trimmed, ips, 0);
            if (structured != null) return structured;
            return redactLine(line, ips, true);
        }
        return redactLine(line, ips, trimmed.startsWith("{"));
    }

    private static String redactLine(String line, Map<String, String> ips, boolean jsonMode) {
        String s = jsonMode
                ? PRIVATE_KV_IN_JSON.matcher(line).replaceAll("$1=(hidden)")
                : PRIVATE_KV.matcher(line).replaceAll("$1=(hidden)");
        s = PRIVATE_JSON.matcher(s).replaceAll("\"$1\":\"(hidden)\"");
        s = PRIVATE_ESCAPED_JSON.matcher(s).replaceAll("\\\\\"$1\\\\\":\\\\\"(hidden)\\\\\"");
        s = MAC.matcher(s).replaceAll("(mac)");
        // Run IPV6 (including IPv4-embedded ::ffff:a.b.c.d / 2001:db8::a.b.c.d) BEFORE IPV4 so prefixes never leak.
        s = replaceIps(IPV6, s, ips);
        s = replaceIps(IPV4, s, ips);
        s = RTSP_USERINFO.matcher(s).replaceAll("rtsp://(host)");
        s = RTSP_HOSTNAME.matcher(s).replaceAll("rtsp://(host)");
        s = redactHostnames(HOST_KV, s, ips, 0);
        s = redactHostnames(HOST_JSON, s, ips, 1);
        s = redactHostnames(HOST_ESCAPED_JSON, s, ips, 2);
        s = redactExceptionHosts(EXC_RESOLVE_HOST, s, ips, true);
        s = redactExceptionHosts(EXC_CONNECT_HOST, s, ips, false);
        s = redactExceptionHosts(EXC_UNKNOWN_HOST, s, ips, false);
        return s;
    }

    /**
     * Key-order-preserving streaming JSON redactor for single-line JSONL records and nested JSON strings:
     * handles arbitrary nested objects and arrays (including arrays containing ']'), preserves exact numeric
     * formatting and key order across JVM and Android, and returns null on malformed or overly deep input.
     */
    private static String tryRedactJsonCompact(String raw, Map<String, String> ips, int depth) {
        if (depth > 12 || raw == null) return null;
        try {
            JsonLineRedactor r = new JsonLineRedactor(raw, ips, depth);
            StringBuilder out = new StringBuilder(raw.length());
            r.skipWs();
            if (r.pos >= r.len) return null;
            char c = raw.charAt(r.pos);
            if (c == '{') r.redactObject(out, 0);
            else if (c == '[') r.redactArray(out, 0);
            else return null;
            r.skipWs();
            return r.pos == r.len ? out.toString() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static final class JsonLineRedactor {
        private static final int MAX_DEPTH = 16;
        private final String s;
        private final int len;
        private final Map<String, String> ips;
        private final int nestedDepth;
        int pos;

        JsonLineRedactor(String s, Map<String, String> ips, int nestedDepth) {
            this.s = s;
            this.len = s.length();
            this.ips = ips;
            this.nestedDepth = nestedDepth;
        }

        void skipWs() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }

        private char expect(char ch) {
            if (pos >= len || s.charAt(pos) != ch) throw new IllegalArgumentException("expected " + ch);
            pos++;
            return ch;
        }

        private String readString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= len) throw new IllegalArgumentException("dangling escape");
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': case '\\': case '/': sb.append(e); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > len) throw new IllegalArgumentException("short unicode");
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("bad escape");
                    }
                } else if (c < 0x20) {
                    throw new IllegalArgumentException("unescaped control");
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private void skipValue(int d) {
            if (d > MAX_DEPTH) throw new IllegalArgumentException("too deep");
            skipWs();
            if (pos >= len) throw new IllegalArgumentException("eof");
            char c = s.charAt(pos);
            if (c == '"') {
                readString();
            } else if (c == '{') {
                pos++;
                skipWs();
                if (pos < len && s.charAt(pos) == '}') { pos++; return; }
                while (true) {
                    skipWs();
                    readString();
                    skipWs();
                    expect(':');
                    skipValue(d + 1);
                    skipWs();
                    if (pos < len && s.charAt(pos) == ',') { pos++; continue; }
                    expect('}');
                    return;
                }
            } else if (c == '[') {
                pos++;
                skipWs();
                if (pos < len && s.charAt(pos) == ']') { pos++; return; }
                while (true) {
                    skipValue(d + 1);
                    skipWs();
                    if (pos < len && s.charAt(pos) == ',') { pos++; continue; }
                    expect(']');
                    return;
                }
            } else {
                skipPrimitive(null);
            }
        }

        private void skipPrimitive(StringBuilder out) {
            int start = pos;
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ',' || c == '}' || c == ']' || c == ' ' || c == '\t' || c == '\r' || c == '\n') break;
                pos++;
            }
            if (pos == start) throw new IllegalArgumentException("empty primitive");
            String tok = s.substring(start, pos);
            if (!"true".equals(tok) && !"false".equals(tok) && !"null".equals(tok)) {
                Double.parseDouble(tok);
            }
            if (out != null) out.append(tok);
        }

        void redactObject(StringBuilder out, int d) {
            if (d > MAX_DEPTH) throw new IllegalArgumentException("too deep");
            expect('{');
            out.append('{');
            skipWs();
            if (pos < len && s.charAt(pos) == '}') { pos++; out.append('}'); return; }
            boolean first = true;
            while (true) {
                if (!first) out.append(',');
                first = false;
                skipWs();
                String key = readString();
                skipWs();
                expect(':');
                out.append(BLog.jsonString(key)).append(':');
                skipWs();
                if (PRIVATE_KEY_EXACT.matcher(key).matches()) {
                    skipValue(d + 1);
                    out.append("\"(hidden)\"");
                } else if ("host".equalsIgnoreCase(key) && pos < len && s.charAt(pos) == '"') {
                    String val = readString();
                    String clean = redactLine(val, ips, true);
                    out.append(BLog.jsonString(hostAlias(clean, ips)));
                } else {
                    redactValue(out, d + 1);
                }
                skipWs();
                if (pos < len && s.charAt(pos) == ',') { pos++; continue; }
                expect('}');
                out.append('}');
                return;
            }
        }

        void redactArray(StringBuilder out, int d) {
            if (d > MAX_DEPTH) throw new IllegalArgumentException("too deep");
            expect('[');
            out.append('[');
            skipWs();
            if (pos < len && s.charAt(pos) == ']') { pos++; out.append(']'); return; }
            boolean first = true;
            while (true) {
                if (!first) out.append(',');
                first = false;
                redactValue(out, d + 1);
                skipWs();
                if (pos < len && s.charAt(pos) == ',') { pos++; continue; }
                expect(']');
                out.append(']');
                return;
            }
        }

        private void redactValue(StringBuilder out, int d) {
            if (d > MAX_DEPTH) throw new IllegalArgumentException("too deep");
            skipWs();
            if (pos >= len) throw new IllegalArgumentException("eof");
            char c = s.charAt(pos);
            if (c == '{') {
                redactObject(out, d);
            } else if (c == '[') {
                redactArray(out, d);
            } else if (c == '"') {
                String val = readString();
                String t = val.trim();
                String inner = (nestedDepth < 6 && ((t.startsWith("{") && t.endsWith("}"))
                        || (t.startsWith("[") && t.endsWith("]"))))
                        ? tryRedactJsonCompact(t, ips, nestedDepth + 1) : null;
                out.append(BLog.jsonString(inner != null ? inner : redactLine(val, ips, false)));
            } else {
                skipPrimitive(out);
            }
        }
    }

    /**
     * Structure-preserving JSON redaction for whole JSON files (scanner-diagnostics.json, stream-map.json,
     * scanners-override.json, runs/*.json): recursively redacts private keys (including nested objects and
     * multi-line arrays) and leaf strings without breaking JSON syntax; falls back to JSON-safe line redaction.
     */
    static String redactJson(String raw, Map<String, String> ips) {
        if (raw == null || raw.isEmpty()) return raw == null ? "" : raw;
        if (ips == null) ips = new LinkedHashMap<>();
        try {
            Object parsed = new JSONTokener(raw).nextValue();
            if (parsed instanceof JSONObject) {
                JSONObject out = redactJsonObject((JSONObject) parsed, ips);
                return raw.indexOf('\n') >= 0 ? out.toString(2) : out.toString();
            }
            if (parsed instanceof JSONArray) {
                JSONArray out = redactJsonArray((JSONArray) parsed, ips);
                return raw.indexOf('\n') >= 0 ? out.toString(2) : out.toString();
            }
        } catch (Exception ignored) {
        }
        StringBuilder sb = new StringBuilder(raw.length());
        String[] lines = raw.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(redactLine(lines[i], ips, true));
        }
        return sb.toString();
    }

    private static JSONObject redactJsonObject(JSONObject in, Map<String, String> ips) throws Exception {
        JSONObject out = new JSONObject();
        for (java.util.Iterator<String> it = in.keys(); it.hasNext(); ) {
            String k = it.next();
            Object v = in.opt(k);
            if (PRIVATE_KEY_EXACT.matcher(k).matches()) {
                out.put(k, "(hidden)");
            } else if ("host".equalsIgnoreCase(k) && v instanceof String) {
                String clean = redactLine((String) v, ips, true);
                out.put(k, hostAlias(clean, ips));
            } else {
                out.put(k, redactJsonValue(v, ips));
            }
        }
        return out;
    }

    private static JSONArray redactJsonArray(JSONArray in, Map<String, String> ips) throws Exception {
        JSONArray out = new JSONArray();
        for (int i = 0; i < in.length(); i++) {
            out.put(redactJsonValue(in.opt(i), ips));
        }
        return out;
    }

    private static Object redactJsonValue(Object v, Map<String, String> ips) throws Exception {
        if (v instanceof JSONObject) return redactJsonObject((JSONObject) v, ips);
        if (v instanceof JSONArray) return redactJsonArray((JSONArray) v, ips);
        if (v instanceof String) {
            String str = (String) v;
            String t = str.trim();
            if ((t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]"))) {
                String inner = tryRedactJsonCompact(t, ips, 1);
                if (inner != null) return inner;
            }
            return redactLine(str, ips, false);
        }
        return v;
    }

    private static String hostAlias(String val, Map<String, String> ips) {
        String hostPart = val;
        String portPart = "";
        int colon = val.lastIndexOf(':');
        if (colon > 0 && val.indexOf(':') == colon && val.substring(colon + 1).matches("\\d+")) {
            hostPart = val.substring(0, colon);
            portPart = val.substring(colon);
        }
        if (hostPart.equals("null") || hostPart.equals("(hidden)") || hostPart.equals("localhost")
                || hostPart.equals("0.0.0.0") || hostPart.startsWith("127.")
                || hostPart.matches("ip\\d+") || hostPart.matches("host\\d+")) {
            return val;
        }
        String mapKey = "host:" + hostPart.toLowerCase(Locale.US);
        String alias = ips.get(mapKey);
        if (alias == null) {
            int n = 1;
            for (String k : ips.keySet()) if (k.startsWith("host:")) n++;
            alias = "host" + n;
            ips.put(mapKey, alias);
        }
        return alias + portPart;
    }

    private static String redactHostnames(Pattern p, String s, Map<String, String> ips, int mode) {
        Matcher m = p.matcher(s);
        if (!m.find()) return s;
        StringBuffer out = new StringBuffer(s.length());
        do {
            String key = m.group(1);
            String repl = hostAlias(m.group(2), ips);
            String whole = mode == 1 ? "\"" + key + "\":\"" + repl + "\""
                    : mode == 2 ? "\\\"" + key + "\\\":\\\"" + repl + "\\\""
                    : key + "=" + repl;
            m.appendReplacement(out, Matcher.quoteReplacement(whole));
        } while (m.find());
        m.appendTail(out);
        return out.toString();
    }

    private static String redactExceptionHosts(Pattern p, String s, Map<String, String> ips, boolean hasSuffix) {
        Matcher m = p.matcher(s);
        if (!m.find()) return s;
        StringBuffer out = new StringBuffer(s.length());
        do {
            String repl = hostAlias(m.group(2), ips);
            String whole = m.group(1) + repl + (hasSuffix ? m.group(3) : "");
            m.appendReplacement(out, Matcher.quoteReplacement(whole));
        } while (m.find());
        m.appendTail(out);
        return out.toString();
    }

    private static String replaceIps(Pattern p, String s, Map<String, String> ips) {
        Matcher m = p.matcher(s);
        if (!m.find()) return s;
        StringBuffer out = new StringBuffer(s.length());
        do {
            String ip = m.group();
            String name;
            if (ip.equals("0.0.0.0") || ip.startsWith("127.") || ip.equals("::") || ip.equals("::1")) name = ip;
            else {
                name = ips.get(ip);
                if (name == null) {
                    int n = 1;
                    for (String k : ips.keySet()) if (!k.startsWith("host:")) n++;
                    name = "ip" + n;
                    ips.put(ip, name);
                }
            }
            m.appendReplacement(out, Matcher.quoteReplacement(name));
        } while (m.find());
        m.appendTail(out);
        return out.toString();
    }

    // ---- digest

    /** Kinds logged every second or per request: too many to say much in a few lines, so the digest skips them. */
    private static final Set<String> NOISY = new HashSet<>(java.util.Arrays.asList(
            "hp_req", "gvcp_rx", "gvcp_ack", "uvc_stats", "stream_stats", "imu_stats", "ctrl_get", "ctrl_set",
            "tcp_connect", "tcp_close", "bridge_prop", "linktest", "fc1_fps_floor",
            "log_exported", "mirror_video", "mirror_bitrate", "mirror_rpc_in", "mirror_rpc_out", "mirror_sig_in",
            "mirror_sig_out", "mirror_js", "mirror_js_console"));
    /** Setup kinds the digest shows in its own section (from the pinned lines), in this order. */
    private static final String[] SETUP_FIRST = {"scanner_model", "scanner_roles"};
    private static final Pattern MODE = Pattern.compile("(\\S+) (\\d+x\\d+)@(\\d+)");

    /** "06:12:01 kind=rtsp_req port=8556" -> "rtsp_req" (null when the line has no kind). */
    static String kindOf(String line) {
        int i = line.indexOf("kind=");
        if (i < 0) return null;
        int e = line.indexOf(' ', i);
        return line.substring(i + 5, e < 0 ? line.length() : e);
    }

    /**
     * One dashboard log line made shorter for the digest: no "kind=", scanner_model without its notes, and
     * usb_vs_modes grouped by format and size ("GREY 640x400@5/10/15/30, 1280x800@5/10") instead of one entry
     * per mode.
     */
    static String compact(String line) {
        String s = line.replaceFirst("kind=", "");
        String kind = kindOf(line);
        if ("scanner_model".equals(kind)) {
            int n = s.indexOf(" notes=");
            if (n >= 0) s = s.substring(0, n);
            s = s.replaceFirst(" registry=.*?(?=\\s[A-Za-z_][A-Za-z0-9_]*=|$)", "");
        } else if ("usb_vs_modes".equals(kind)) {
            int m = s.indexOf(" modes=");
            if (m >= 0) {
                Map<String, Map<String, List<String>>> byFormat = new LinkedHashMap<>();
                Matcher mm = MODE.matcher(s.substring(m + 7));
                while (mm.find()) {
                    byFormat.computeIfAbsent(mm.group(1), k -> new LinkedHashMap<>())
                            .computeIfAbsent(mm.group(2), k -> new ArrayList<>()).add(mm.group(3));
                }
                StringBuilder sb = new StringBuilder(s.substring(0, m)).append(" modes=");
                boolean firstFmt = true;
                for (Map.Entry<String, Map<String, List<String>>> f : byFormat.entrySet()) {
                    if (!firstFmt) sb.append("; ");
                    firstFmt = false;
                    sb.append(f.getKey()).append(' ');
                    boolean firstSize = true;
                    for (Map.Entry<String, List<String>> sz : f.getValue().entrySet()) {
                        if (!firstSize) sb.append(", ");
                        firstSize = false;
                        sb.append(sz.getKey()).append('@').append(String.join("/", sz.getValue()));
                    }
                }
                s = sb.toString();
            }
        }
        return s;
    }

    /** Length of s once URL-encoded the way DeviceReport encodes it. */
    static int encodedLength(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20").length();
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The digest: a header naming where the full log is (`fullLog`, e.g. the archive's file name), then the
     * scanner setup and the newest lines that aren't per-second noise, redacted, at most `maxEncoded` characters
     * once URL-encoded. When space runs out: scanner model and roles first, then up to 8 recent lines, the
     * usb_vs_modes lines, more recent lines, and last usb_open.
     */
    static String digest(List<String> pinned, List<String> recent, String fullLog, int maxEncoded) {
        Map<String, String> ips = new LinkedHashMap<>();
        String header = "Log digest. Full log: " + fullLog + "\n";
        int used = encodedLength(header);
        if (used > maxEncoded) return "";

        Map<String, String> setupByKind = new LinkedHashMap<>();   // pinned, per slot
        for (String p : pinned) {
            String k = kindOf(p);
            if (k == null || k.equals("app_version") || k.equals("bridge_started") || k.equals("scanner_ready")) continue;
            String key = pinKey(p);
            if (key == null) key = k;
            setupByKind.put(key, compact(redact(p, ips)));
        }
        List<String> rec = new ArrayList<>();
        for (String r : recent) {
            String k = kindOf(r);
            String pk = pinKey(r);
            if (k != null && (NOISY.contains(k) || setupByKind.containsKey(k)
                    || (pk != null && setupByKind.containsKey(pk)) || k.equals("usb_vs_modes"))) continue;
            rec.add(compact(redact(r, ips)));
        }

        String setupTitle = "-- Scanner setup --\n", recentTitle = "-- Recent --\n";
        List<String> setup = new ArrayList<>();
        int[] budget = {maxEncoded - used - encodedLength(setupTitle) - encodedLength(recentTitle)};
        for (String k : SETUP_FIRST) take(setupByKind.remove(k), setup, budget);
        int newest = rec.size();                                  // rec[newest..] are taken
        newest = takeRecent(rec, newest, 8, budget);
        List<String> later = new ArrayList<>();
        for (Map.Entry<String, String> e : new ArrayList<>(setupByKind.entrySet()))
            if (e.getKey().startsWith("usb_vs_modes")) take(setupByKind.remove(e.getKey()), setup, budget);
        newest = takeRecent(rec, newest, Integer.MAX_VALUE, budget);
        for (String v : setupByKind.values()) take(v, later, budget);
        setup.addAll(later);

        StringBuilder sb = new StringBuilder(header);
        if (!setup.isEmpty()) {
            sb.append(setupTitle);
            for (String l : setup) sb.append(l).append('\n');
        }
        if (newest < rec.size()) {
            sb.append(recentTitle);
            for (int i = newest; i < rec.size(); i++) sb.append(rec.get(i)).append('\n');
        }
        return sb.toString().trim();
    }

    private static void take(String line, List<String> out, int[] budget) {
        if (line == null) return;
        int n = encodedLength(line + "\n");
        if (n > budget[0]) return;
        out.add(line);
        budget[0] -= n;
    }

    /** Takes up to `max` more lines from the end of `rec` (newest first) while they fit; returns the new start. */
    private static int takeRecent(List<String> rec, int start, int max, int[] budget) {
        for (int taken = 0; start > 0 && taken < max; taken++) {
            int n = encodedLength(rec.get(start - 1) + "\n");
            if (n > budget[0]) break;
            budget[0] -= n;
            start--;
        }
        return start;
    }

    // ---- readable text and archive

    /**
     * The readable log, redacted: `firstLine`, the scanner setup lines (usb_vs_modes grouped), then as many of
     * the newest recent lines as fit in `maxChars`. The GitHub app's report body, and summary.txt in the archive.
     */
    static String readable(List<String> pinned, List<String> recent, String firstLine, int maxChars,
                           Map<String, String> ips) {
        StringBuilder head = new StringBuilder(firstLine).append('\n');
        if (!pinned.isEmpty()) {
            head.append("\n-- Scanner setup (latest) --\n");
            for (String p : pinned) head.append(compact(redact(p, ips))).append('\n');
        }
        List<String> tail = new ArrayList<>();
        for (String r : recent) tail.add(redact(r, ips));
        int budget = maxChars - head.length() - 40, from = tail.size();
        while (from > 0 && budget - tail.get(from - 1).length() - 1 >= 0) budget -= tail.get(--from).length() + 1;
        StringBuilder sb = new StringBuilder(head);
        sb.append("\n-- Last ").append(tail.size() - from).append(" lines --\n");
        for (int i = from; i < tail.size(); i++) sb.append(tail.get(i)).append('\n');
        return sb.toString().trim();
    }

    /** summary.txt in the archive: the readable log with the app line, and where the rest is. */
    static String summary(List<String> pinned, List<String> recent, String appLine, Map<String, String> ips) {
        String first = "CR-ROAR diagnostic log (serial numbers, Wi-Fi names, passwords, hostnames, MAC and IP addresses removed)"
                + (appLine != null && !appLine.isEmpty() ? "\n" + appLine : "");
        return readable(pinned, recent, first, Integer.MAX_VALUE / 2, ips)
                + "\n\nFiles in this archive:\n"
                + "- summary.txt: scanner setup and recent events\n"
                + "- scanner-diagnostics.json: live/attached scanner USB, UVC, XU, model, and runtime telemetry (no secrets)\n"
                + "- usb-descriptors.bin: raw binary USB descriptors (no strings/serials)\n"
                + "- bridge.1.jsonl / bridge.jsonl: full redacted bridge JSONL log, oldest first\n"
                + "- mirror.1.jsonl / mirror.jsonl: full redacted Mirror process JSONL log (when present)\n"
                + "- stream-map.json / scanners-override.json / runs/*.json: local overrides & crash snapshots (when present)\n";
    }

    /**
     * Writes the archive: summary.txt, scanner-diagnostics.json, usb-descriptors.bin, redacted bridge.1.jsonl /
     * bridge.jsonl, stream-map.json, scanners-override.json, and crash records (runs/*.json).
     */
    static void writeZip(OutputStream os, File filesDir, List<String> pinned, List<String> recent, String appLine)
            throws IOException {
        writeZip(os, filesDir, pinned, recent, appLine, null, new LinkedHashMap<>());
    }

    static void writeZip(OutputStream os, File filesDir, List<String> pinned, List<String> recent, String appLine,
                         String scannerDiagJson) throws IOException {
        writeZip(os, filesDir, pinned, recent, appLine, scannerDiagJson, new LinkedHashMap<>());
    }

    static void writeZip(OutputStream os, File filesDir, List<String> pinned, List<String> recent, String appLine,
                         String scannerDiagJson, Map<String, String> ips) throws IOException {
        if (ips == null) ips = new LinkedHashMap<>();
        try (ZipOutputStream z = new ZipOutputStream(os)) {
            Writer w = new BufferedWriter(new OutputStreamWriter(z, StandardCharsets.UTF_8), 32768);
            z.putNextEntry(new ZipEntry("summary.txt"));
            w.write(summary(pinned, recent, appLine, ips));
            w.flush();
            z.closeEntry();
            if (scannerDiagJson != null && !scannerDiagJson.isEmpty()) {
                z.putNextEntry(new ZipEntry("scanner-diagnostics.json"));
                w.write(redactJson(scannerDiagJson, ips));
                w.write('\n');
                w.flush();
                z.closeEntry();
            }
            addRawBinary(z, new File(filesDir, "otter_descriptors.bin"), "usb-descriptors.bin");
            // Open both rotated log files inside one FILE_LOCK so a concurrent rotation cannot duplicate or skip lines.
            FileInputStream oldLog = null, curLog = null;
            synchronized (BLog.FILE_LOCK) {
                File fOld = new File(filesDir, "bridge.1.jsonl");
                File fCur = new File(filesDir, "bridge.jsonl");
                if (fOld.isFile()) try { oldLog = new FileInputStream(fOld); } catch (IOException ignored) { }
                if (fCur.isFile()) try { curLog = new FileInputStream(fCur); } catch (IOException ignored) { }
            }
            try {
                if (oldLog != null) addRedactedStream(z, w, oldLog, "bridge.1.jsonl", ips);
                oldLog = null;
                if (curLog != null) addRedactedStream(z, w, curLog, "bridge.jsonl", ips);
                curLog = null;
            } finally {
                if (oldLog != null) try { oldLog.close(); } catch (IOException ignored) { }
                if (curLog != null) try { curLog.close(); } catch (IOException ignored) { }
            }
            // Isolated :mirror process writes its own rotated log files (zero cross-process contention).
            FileInputStream oldMirror = null, curMirror = null;
            File fmOld = new File(filesDir, "mirror.1.jsonl");
            File fmCur = new File(filesDir, "mirror.jsonl");
            if (fmOld.isFile()) try { oldMirror = new FileInputStream(fmOld); } catch (IOException ignored) { }
            if (fmCur.isFile()) try { curMirror = new FileInputStream(fmCur); } catch (IOException ignored) { }
            try {
                if (oldMirror != null) addRedactedStream(z, w, oldMirror, "mirror.1.jsonl", ips);
                oldMirror = null;
                if (curMirror != null) addRedactedStream(z, w, curMirror, "mirror.jsonl", ips);
                curMirror = null;
            } finally {
                if (oldMirror != null) try { oldMirror.close(); } catch (IOException ignored) { }
                if (curMirror != null) try { curMirror.close(); } catch (IOException ignored) { }
            }
            for (String name : new String[]{"stream_map.json", "scanners.json"}) {
                String entry = name.equals("scanners.json") ? "scanners-override.json" : "stream-map.json";
                addRedactedJson(z, w, new File(filesDir, name), entry, ips);
            }
            File[] runs = new File(filesDir, CrashRecord.DIR).listFiles((d, n) -> n.endsWith(".json"));
            if (runs != null) {
                java.util.Arrays.sort(runs);
                for (File r : runs) addRedactedJson(z, w, r, "runs/" + r.getName(), ips);
            }
            z.finish();
        }
    }

    private static void addRawBinary(ZipOutputStream z, File f, String entry) throws IOException {
        if (!f.isFile() || f.length() <= 0 || f.length() > 256 * 1024) return;
        FileInputStream in;
        try {
            in = new FileInputStream(f);
        } catch (IOException e) {
            return;
        }
        try (FileInputStream fis = in) {
            z.putNextEntry(new ZipEntry(entry));
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) z.write(buf, 0, n);
            z.closeEntry();
        }
    }

    private static void addRedactedStream(ZipOutputStream z, Writer w, FileInputStream fis, String entry,
                                          Map<String, String> ips) throws IOException {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
            z.putNextEntry(new ZipEntry(entry));
            String line;
            while ((line = r.readLine()) != null) {
                w.write(redact(line, ips));
                w.write('\n');
            }
            w.flush();
            z.closeEntry();
        }
    }

    private static void addRedactedJson(ZipOutputStream z, Writer w, File f, String entry, Map<String, String> ips)
            throws IOException {
        FileInputStream fis;
        synchronized (BLog.FILE_LOCK) {
            if (!f.isFile() || f.length() > 2 * 1024 * 1024) return;
            try {
                fis = new FileInputStream(f);
            } catch (IOException e) {
                return;
            }
        }
        String raw;
        try (FileInputStream in = fis) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            raw = bo.toString("UTF-8");
        }
        z.putNextEntry(new ZipEntry(entry));
        w.write(redactJson(raw, ips));
        w.write('\n');
        w.flush();
        z.closeEntry();
    }

    // ---- recent lines from the log files

    /** How much of the log files to read for the recent lines: several times what a report body can hold. */
    static final int TAIL_BYTES = 256 * 1024;

    /**
     * The newest log lines from bridge.jsonl (and the end of bridge.1.jsonl when that's short), oldest first, in
     * the dashboard's "HH:mm:ss kind=... key=value" form. Unlike BLog's in-memory ring (300 lines, this run only),
     * the files survive restarts and crashes. Empty when there's no log file.
     */
    static List<String> recentFromFiles(File filesDir, int maxBytes) {
        return recentFromFiles(filesDir, maxBytes, new LinkedHashMap<>());
    }

    static List<String> recentFromFiles(File filesDir, int maxBytes, Map<String, String> ips) {
        if (ips == null) ips = new LinkedHashMap<>();
        File cur = new File(filesDir, "bridge.jsonl"), old = new File(filesDir, "bridge.1.jsonl");
        List<String> bridgeLines = new ArrayList<>();
        synchronized (BLog.FILE_LOCK) {
            long curLen = cur.isFile() ? cur.length() : 0;
            if (curLen < maxBytes) bridgeLines.addAll(tail(old, (int) (maxBytes - curLen)));
            bridgeLines.addAll(tail(cur, maxBytes));
        }
        File mCur = new File(filesDir, "mirror.jsonl"), mOld = new File(filesDir, "mirror.1.jsonl");
        List<String> mirrorLines = new ArrayList<>();
        int mirrorBudget = Math.max(Math.min(maxBytes, 32 * 1024), maxBytes / 2);
        long mCurLen = mCur.isFile() ? mCur.length() : 0;
        if (mCurLen < mirrorBudget) mirrorLines.addAll(tail(mOld, (int) (mirrorBudget - mCurLen)));
        mirrorLines.addAll(tail(mCur, mirrorBudget));
        List<String> lines = mirrorLines.isEmpty() ? bridgeLines : mergeChronologicalJsonl(bridgeLines, mirrorLines);
        List<String> out = new ArrayList<>(lines.size());
        java.text.SimpleDateFormat hms = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US);
        for (String l : lines) out.add(humanize(redact(l, ips), hms));
        return out;
    }

    /** Stable chronological merge of bridge.jsonl and mirror.jsonl lines by their leading {@code "t"} epoch timestamp. */
    static List<String> mergeChronologicalJsonl(List<String> a, List<String> b) {
        if (a.isEmpty()) return b;
        if (b.isEmpty()) return a;
        List<String> out = new ArrayList<>(a.size() + b.size());
        int i = 0, j = 0;
        long ta = extractTimestampMs(a.get(0)), tb = extractTimestampMs(b.get(0));
        while (i < a.size() && j < b.size()) {
            if (ta <= tb) {
                out.add(a.get(i++));
                if (i < a.size()) ta = extractTimestampMs(a.get(i));
            } else {
                out.add(b.get(j++));
                if (j < b.size()) tb = extractTimestampMs(b.get(j));
            }
        }
        while (i < a.size()) out.add(a.get(i++));
        while (j < b.size()) out.add(b.get(j++));
        return out;
    }

    static long extractTimestampMs(String jsonLine) {
        if (jsonLine == null) return Long.MAX_VALUE;
        int idx = jsonLine.indexOf("\"t\":");
        if (idx < 0 || idx > 16) return Long.MAX_VALUE;
        int p = idx + 4, n = jsonLine.length();
        while (p < n && jsonLine.charAt(p) == ' ') p++;
        int end = p;
        while (end < n) {
            char c = jsonLine.charAt(end);
            if ((c >= '0' && c <= '9') || c == '.') end++;
            else break;
        }
        if (end <= p) return Long.MAX_VALUE;
        try {
            return Math.round(Double.parseDouble(jsonLine.substring(p, end)) * 1000.0);
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    /** The complete lines in the last `maxBytes` of a file (a partial first line is dropped). */
    static List<String> tail(File f, int maxBytes) {
        List<String> out = new ArrayList<>();
        if (maxBytes <= 0 || !f.isFile()) return out;
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r")) {
            long len = r.length(), start = Math.max(0, len - maxBytes);
            byte[] buf = new byte[(int) (len - start)];
            r.seek(start);
            r.readFully(buf);
            String s = new String(buf, StandardCharsets.UTF_8);
            if (start > 0) {
                int nl = s.indexOf('\n');
                s = nl < 0 ? "" : s.substring(nl + 1);
            }
            for (String l : s.split("\n")) if (!l.trim().isEmpty()) out.add(l);
        } catch (IOException ignored) {
        }
        return out;
    }

    /**
     * One bridge.jsonl line ({"t":1730.123,"kind":"x","k":v,...}, flat, as BLog writes it) in the dashboard's form:
     * "HH:mm:ss kind=x k=v", keys in file order. Anything else comes back unchanged.
     */
    static String humanize(String json) {
        return humanize(json, null);
    }

    private static String humanize(String json, java.text.SimpleDateFormat hms) {
        String s = json.trim();
        if (!s.startsWith("{") || !s.endsWith("}")) return json;
        try {
            int[] i = {1};
            String time = null, kind = null;
            StringBuilder rest = new StringBuilder();
            while (true) {
                skip(s, i);
                if (s.charAt(i[0]) == '}') break;
                String key = string(s, i);
                skip(s, i);
                if (s.charAt(i[0]++) != ':') return json;
                skip(s, i);
                String val;
                char c = s.charAt(i[0]);
                if (c == '"') val = string(s, i);
                else {
                    int end = c == '[' ? s.indexOf(']', i[0]) + 1 : i[0];
                    if (c != '[') while (end < s.length() && s.charAt(end) != ',' && s.charAt(end) != '}') end++;
                    if (end <= i[0]) return json;
                    val = s.substring(i[0], end).trim();
                    i[0] = end;
                }
                if (key.equals("t")) {
                    long ms = Math.round(Double.parseDouble(val) * 1000);
                    java.text.SimpleDateFormat fmt = hms != null ? hms : new java.text.SimpleDateFormat("HH:mm:ss", Locale.US);
                    time = fmt.format(new java.util.Date(ms));
                } else if (key.equals("kind")) kind = val;
                else rest.append(' ').append(key).append('=').append(val.replace('\r', ' ').replace('\n', ' '));
            }
            if (kind == null) return json;
            return (time != null ? time + " " : "") + "kind=" + kind + rest;
        } catch (RuntimeException e) {
            return json;
        }
    }

    private static void skip(String s, int[] i) {
        while (s.charAt(i[0]) == ' ' || s.charAt(i[0]) == ',') i[0]++;
    }

    /** A JSON string starting at i (the opening quote), unescaped; i ends after the closing quote. */
    private static String string(String s, int[] i) {
        if (s.charAt(i[0]) != '"') throw new IllegalArgumentException("not a string");
        StringBuilder sb = new StringBuilder();
        for (int j = i[0] + 1; ; j++) {
            char c = s.charAt(j);
            if (c == '"') {
                i[0] = j + 1;
                return sb.toString();
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            char e = s.charAt(++j);
            switch (e) {
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'u': sb.append((char) Integer.parseInt(s.substring(j + 1, j + 5), 16)); j += 4; break;
                default: sb.append(e);
            }
        }
    }

    /**
     * The setup kinds kept for the report (BLog pins the same ones in memory): the scanner's, plus
     * tcp_tune_legacy, the Android 8/9 socket workaround in StallGuard.
     */
    static final Set<String> PINNED_KINDS = new HashSet<>(java.util.Arrays.asList(
            "app_version", "bridge_started", "scanner_ready", "usb_open", "usb_claim", "usb_vs_modes",
            "xu_found", "xu_using", "probe", "probe_failed", "scanner_model", "scanner_roles", "scanner_roles_mismatch",
            "fc1_synth_skipped", "ir_fps_capped", "color_fps_capped", "ir_light_unknown", "ir_jpeg_quality",
            "effective_profiles", "work_mode_set", "stream_start", "ir_decimation", "color_mjpg_adapt",
            "blocked_opcode", "wifi_caps", "network_locked", "tcp_tune_legacy",
            "mirror_offer_watchdog", "mirror_webview_gone"));

    private static final Pattern IFACE = Pattern.compile(" iface=(\\S+)");
    private static final Pattern PORT = Pattern.compile(" port=(\\S+)");
    private static final Pattern VC = Pattern.compile(" vc(?:_iface)?=(\\S+)");
    private static final Pattern UNIT = Pattern.compile(" unit=(\\S+)");

    /** A setup line's slot: per interface for usb_vs_modes/usb_claim, per (vc,unit) for xu_found, per port for stream_start. */
    static String pinKey(String line) {
        String k = kindOf(line);
        if (k == null || !PINNED_KINDS.contains(k)) return null;
        if ("usb_vs_modes".equals(k) || "usb_claim".equals(k)) {
            Matcher m = IFACE.matcher(line);
            return m.find() ? k + " " + m.group(1) : k;
        }
        if ("xu_found".equals(k)) {
            Matcher mv = VC.matcher(line), mu = UNIT.matcher(line);
            if (mv.find() && mu.find()) return k + " " + mv.group(1) + ":" + mu.group(1);
            return k;
        }
        if ("stream_start".equals(k)) {
            Matcher mp = PORT.matcher(line);
            return mp.find() ? k + " " + mp.group(1) : k;
        }
        return k;
    }

    /**
     * The scanner setup lines: the newest per slot found in `recent` (from the files, so they survive a restart),
     * replaced by this run's own (`memory`, from BLog) where it has them.
     */
    static List<String> mergePinned(List<String> recent, List<String> memory) {
        Map<String, String> bySlot = new LinkedHashMap<>();
        for (String l : recent) {
            String k = pinKey(l);
            if (k != null) bySlot.put(k, l);
        }
        for (String l : memory) {
            String k = pinKey(l);
            if (k != null) bySlot.put(k, l);
        }
        return new ArrayList<>(bySlot.values());
    }

    /** "crroar-log-20261109-0612.zip" for the given time. */
    static String fileName(long ms) {
        return "crroar-log-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new java.util.Date(ms)) + ".zip";
    }
}
