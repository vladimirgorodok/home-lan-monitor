package ru.home.lanmonitor;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Клиент админ-панели роутера Transservice TS-4022 (Realtek Boa / GPON).
 *
 * Общается с роутером по HTTP/1.0 через «сырой» сокет: прошивка на базе Boa
 * отдаёт заголовки, которые не переваривают обычные HTTP-клиенты, зато ручной
 * разбор работает стабильно. Полный перенос логики routemon/router.py.
 */
public class RouterClient {

    public static final int WIFI_2G = 5;
    public static final int WIFI_5G = 6;

    public static class RouterError extends Exception {
        public RouterError(String m) { super(m); }
    }
    public static class RouterBusy extends RouterError {
        public RouterBusy(String m) { super(m); }
    }
    public static class RouterAuthError extends RouterError {
        public RouterAuthError(String m) { super(m); }
    }
    public static class RouterUnreachable extends RouterError {
        public RouterUnreachable(String m) { super(m); }
    }

    private final String host;
    private final String username;
    private final String password;
    private final int timeoutMs;      // тайм-аут на сокет
    private final int readTimeoutMs;  // тайм-аут на чтение ответа
    private String sessionid;

    public RouterClient(String host, String username, String password) {
        this(host, username, password, 8000, 15000);
    }

    public RouterClient(String host, String username, String password, int timeoutMs, int readTimeoutMs) {
        this.host = host == null || host.isEmpty() ? "192.168.0.1" : host;
        this.username = username == null || username.isEmpty() ? "admin" : username;
        this.password = password == null ? "" : password;
        this.timeoutMs = timeoutMs;
        this.readTimeoutMs = readTimeoutMs;
    }

    // ------------------------------------------------------------- утилиты

    /** URL-кодирование как в admin/common.js (пробел → +). */
    static String enc(String value) {
        if (value == null) value = "";
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length);
        for (byte bb : bytes) {
            int c = bb & 0xFF;
            boolean keep = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '*' || c == '-' || c == '.' || c == '_';
            if (keep) sb.append((char) c);
            else if (c == ' ') sb.append('+');
            else sb.append('%').append(String.format(Locale.US, "%02X", c));
        }
        return sb.toString();
    }

    /** postSecurityFlag из postTableEncrypt() в admin/common.js. */
    static int checksum(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        long total = 0;
        for (int i = 0; i < data.length; i += 4) {
            long word = 0;
            for (int j = 0; j < 4 && i + j < data.length; j++) {
                word += ((long) (data[i + j] & 0xFF)) << (24 - 8 * j);
            }
            total += word;
        }
        long sum = (total & 0xFFFFL) + (total >> 16);
        return (int) ((~sum) & 0xFFFFL);
    }

    private static final String MD5_ALPHABET =
            "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    private static String to64(int value, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(MD5_ALPHABET.charAt(value & 0x3F));
            value >>= 6;
        }
        return sb.toString();
    }

    /** md5-crypt ($1$) — пароль, который ждёт прошивка роутера. */
    static String md5Crypt(String password, String salt) throws RouterError {
        try {
            byte[] pw = password.getBytes(StandardCharsets.UTF_8);
            byte[] magic = "$1$".getBytes(StandardCharsets.US_ASCII);
            byte[] saltB = (salt == null ? "$1$" : salt).getBytes(StandardCharsets.US_ASCII);
            if (saltB.length >= 3 && saltB[0] == magic[0] && saltB[1] == magic[1] && saltB[2] == magic[2]) {
                saltB = Arrays.copyOfRange(saltB, 3, saltB.length);
            }
            if (saltB.length > 8) saltB = Arrays.copyOf(saltB, 8);

            MessageDigest ctx = MessageDigest.getInstance("MD5");
            ctx.update(pw);
            ctx.update(magic);
            ctx.update(saltB);

            MessageDigest altMd = MessageDigest.getInstance("MD5");
            altMd.update(pw);
            altMd.update(saltB);
            altMd.update(pw);
            byte[] alt = altMd.digest();

            int i = pw.length;
            while (i > 0) {
                ctx.update(alt, 0, Math.min(16, i));
                i -= 16;
            }
            i = pw.length;
            while (i != 0) {
                ctx.update((i & 1) != 0 ? new byte[]{0} : new byte[]{pw[0]});
                i >>= 1;
            }
            byte[] digest = ctx.digest();

            for (int k = 0; k < 1000; k++) {
                MessageDigest md = MessageDigest.getInstance("MD5");
                md.update((k & 1) != 0 ? pw : digest);
                if (k % 3 != 0) md.update(saltB);
                if (k % 7 != 0) md.update(pw);
                md.update((k & 1) != 0 ? digest : pw);
                digest = md.digest();
            }

            StringBuilder encoded = new StringBuilder();
            int[][] groups = {{0, 6, 12}, {1, 7, 13}, {2, 8, 14}, {3, 9, 15}, {4, 10, 5}};
            for (int[] g : groups) {
                int value = ((digest[g[0]] & 0xFF) << 16) | ((digest[g[1]] & 0xFF) << 8) | (digest[g[2]] & 0xFF);
                encoded.append(to64(value, 4));
            }
            encoded.append(to64(digest[11] & 0xFF, 2));
            return "$1$" + new String(saltB, StandardCharsets.US_ASCII) + "$" + encoded;
        } catch (Exception e) {
            throw new RouterError("Не удалось посчитать хеш пароля: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- HTTP

    private static int indexOf(byte[] data, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= data.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /** Возвращает пару {заголовки, тело}. */
    private String[] request(String method, String path, String body) throws RouterError {
        Socket sock = new Socket();
        try {
            sock.connect(new InetSocketAddress(host, 80), timeoutMs);
            sock.setSoTimeout(readTimeoutMs);
        } catch (Exception e) {
            try { sock.close(); } catch (Exception ignore) {}
            throw new RouterUnreachable("Роутер " + host + " недоступен: " + shortMsg(e));
        }
        try {
            StringBuilder head = new StringBuilder();
            head.append(method).append(' ').append(path).append(" HTTP/1.0\r\n")
                .append("Host: ").append(host).append("\r\n")
                .append("User-Agent: home-lan-monitor/1.0\r\n")
                .append("Accept: */*\r\n");
            if (sessionid != null) head.append("Cookie: sessionid=").append(sessionid).append("\r\n");
            byte[] bodyBytes = body != null ? body.getBytes(StandardCharsets.UTF_8) : null;
            if (bodyBytes != null) {
                head.append("Content-Type: application/x-www-form-urlencoded\r\n")
                    .append("Content-Length: ").append(bodyBytes.length).append("\r\n");
            }
            OutputStream out = sock.getOutputStream();
            out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
            if (bodyBytes != null) out.write(bodyBytes);
            out.flush();

            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[65536];
            int n;
            try {
                InputStream in = sock.getInputStream();
                while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            } catch (SocketTimeoutException e) {
                throw new RouterUnreachable("Тайм-аут связи с роутером");
            }
            byte[] raw = buf.toByteArray();
            byte[] sep = {'\r', '\n', '\r', '\n'};
            int idx = indexOf(raw, sep);
            if (idx < 0) {
                return new String[]{new String(raw, StandardCharsets.ISO_8859_1), ""};
            }
            String headStr = new String(raw, 0, idx, StandardCharsets.ISO_8859_1);
            String payload = new String(raw, idx + 4, raw.length - idx - 4, StandardCharsets.UTF_8);
            return new String[]{headStr, payload};
        } catch (RouterError e) {
            throw e;
        } catch (Exception e) {
            throw new RouterUnreachable("Ошибка связи с роутером: " + shortMsg(e));
        } finally {
            try { sock.close(); } catch (Exception ignore) {}
        }
    }

    private static String shortMsg(Exception e) {
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m;
    }

    private static final Pattern SESSION = Pattern.compile("sessionid=([0-9a-fA-F]+)");

    public synchronized String login() throws RouterError {
        if (password.isEmpty()) throw new RouterAuthError("Пароль роутера не задан");
        String pwHash = md5Crypt(password, "$1$");
        String prefix = "challenge=" + enc("") + "&"
                + "username=" + enc(username) + "&"
                + "password=" + enc(pwHash) + "&"
                + "submit-url=" + enc("/admin/login.asp") + "&"
                + "save=" + enc("Авторизоваться") + "&";
        String body = prefix + "postSecurityFlag=" + checksum(prefix);
        String[] res = request("POST", "/boaform/admin/formLogin", body);
        if (res[1].contains("другой пользователь")) {
            throw new RouterBusy("Роутер занят другой админ-сессией");
        }
        if (res[1].contains("formLogin") && res[1].toLowerCase().contains("неверн")) {
            throw new RouterAuthError("Неверный пароль роутера");
        }
        Matcher m = SESSION.matcher(res[0]);
        if (!m.find()) throw new RouterAuthError("Роутер не выдал sessionid — проверьте пароль");
        sessionid = m.group(1);
        return sessionid;
    }

    /** Страница входа вместо запрошенной — сессия не принята. */
    static boolean isLoginPage(String payload) {
        if (payload == null || payload.trim().isEmpty()) return true;
        String low = payload.toLowerCase();
        if (low.contains("formlogin") || low.contains("авторизоваться")) return true;
        return low.contains("login.asp") && low.contains("window.open");
    }

    public synchronized String get(String path) throws RouterError {
        String[] res = request("GET", path, null);
        if (isLoginPage(res[1])) {
            login();
            res = request("GET", path, null);
            if (isLoginPage(res[1])) throw new RouterBusy("Роутер занят другой админ-сессией");
        }
        return res[1];
    }

    public synchronized String post(String path, List<String[]> fields) throws RouterError {
        StringBuilder prefix = new StringBuilder();
        for (String[] f : fields) prefix.append(f[0]).append('=').append(enc(f[1])).append('&');
        String body = prefix + "postSecurityFlag=" + checksum(prefix.toString());
        String[] res = request("POST", path, body);
        if (isLoginPage(res[1])) {
            login();
            res = request("POST", path, body);
            if (isLoginPage(res[1])) throw new RouterBusy("Роутер занят другой админ-сессией");
        }
        return res[1];
    }

    // ------------------------------------------------------------- разбор

    private static final Pattern BR = Pattern.compile("<br\\s*/?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG = Pattern.compile("<[^>]+>");
    private static final Pattern WS = Pattern.compile("\\s+");
    private static final Pattern CELL = Pattern.compile("((?:(?!</?t[dh])[\\s\\S])*?)");

    static String stripTags(String value) {
        if (value == null) return "";
        String v = BR.matcher(value).replaceAll(", ");
        v = TAG.matcher(v).replaceAll("");
        v = WS.matcher(v).replaceAll(" ").trim();
        int s = 0, e = v.length();
        while (s < e && (v.charAt(s) == ' ' || v.charAt(s) == ',')) s++;
        while (e > s && (v.charAt(e - 1) == ' ' || v.charAt(e - 1) == ',')) e--;
        return v.substring(s, e);
    }

    private static String rstripColon(String v) {
        int e = v.length();
        while (e > 0 && v.charAt(e - 1) == ':') e--;
        return v.substring(0, e).trim();
    }

    /** Достаёт JS-массив `let name = [...]` со страницы. */
    static JSONArray jsonArray(String page, String name) {
        Pattern p = Pattern.compile(
                "(?:let|var)\\s+" + Pattern.quote(name) + "\\s*=\\s*(\\[.*?\\])\\s*;",
                Pattern.DOTALL);
        Matcher m = p.matcher(page);
        if (!m.find()) return null;
        try {
            return new JSONArray(m.group(1));
        } catch (JSONException e) {
            return null;
        }
    }

    /** Таблицы вида <th>ключ</th><td>значение</td>. */
    static LinkedHashMap<String, String> kvTable(String page) {
        Pattern p = Pattern.compile(
                "<th[^>]*>" + CELL.pattern() + "</th>\\s*<td[^>]*>" + CELL.pattern() + "</td>",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        Matcher m = p.matcher(page);
        while (m.find()) {
            out.put(rstripColon(stripTags(m.group(1))), stripTags(m.group(2)));
        }
        return out;
    }

    public List<JSONObject> devices() throws RouterError, JSONException {
        LinkedHashMap<String, JSONObject> found = new LinkedHashMap<>();
        for (String path : new String[]{"/wired-clients.asp", "/wlan-clients.asp"}) {
            String page;
            try {
                page = get(path);
            } catch (RouterError e) {
                continue;
            }
            JSONArray clients = jsonArray(page, "clients");
            if (clients == null) continue;
            for (int i = 0; i < clients.length(); i++) {
                JSONObject c = clients.optJSONObject(i);
                if (c == null) continue;
                String mac = c.optString("mac", "").toLowerCase(Locale.US);
                if (mac.isEmpty()) continue;
                JSONObject target = found.get(mac);
                if (target == null) {
                    target = new JSONObject();
                    found.put(mac, target);
                }
                for (Iterator<String> it = c.keys(); it.hasNext(); ) {
                    String k = it.next();
                    target.put(k, c.get(k));
                }
            }
        }
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject c : found.values()) out.add(normalizeClient(c));
        return out;
    }

    public JSONArray ports() throws RouterError, JSONException {
        JSONArray arr = jsonArray(get("/wired-clients.asp"), "ports_info");
        return arr == null ? new JSONArray() : arr;
    }

    /** Счётчики пакетов по интерфейсам со страницы статистики. */
    public List<JSONObject> interfaces() throws RouterError, JSONException {
        String page = get("/admin/stats.asp");
        Pattern trP = Pattern.compile("<tr[^>]*>(.*?)</tr>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
        Pattern tdP = Pattern.compile("<td[^>]*>(.*?)</td>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
        Pattern digits = Pattern.compile("[^0-9]");
        List<JSONObject> rows = new ArrayList<>();
        Matcher tr = trP.matcher(page);
        while (tr.find()) {
            Matcher td = tdP.matcher(tr.group(1));
            List<String> cells = new ArrayList<>();
            while (td.find()) cells.add(td.group(1));
            if (cells.size() < 7) continue;
            String name = stripTags(cells.get(0));
            if (name.isEmpty()) continue;
            long[] nums = new long[6];
            for (int i = 0; i < 6; i++) {
                String d = digits.matcher(cells.get(i + 1)).replaceAll("");
                nums[i] = d.isEmpty() ? 0L : parseLongSafe(d);
            }
            JSONObject o = new JSONObject();
            o.put("iface", name);
            o.put("rxpkt", nums[0]);
            o.put("rxerr", nums[1]);
            o.put("rxdrop", nums[2]);
            o.put("txpkt", nums[3]);
            o.put("txerr", nums[4]);
            o.put("txdrop", nums[5]);
            rows.add(o);
        }
        return rows;
    }

    private static final Pattern DIGITS_ONLY = Pattern.compile("^\\d+$");

    public JSONObject ponStats() throws RouterError, JSONException {
        String page = get("/admin/pon-stats.asp");
        Pattern p = Pattern.compile(
                "<th>" + CELL.pattern() + "</th>\\s*<td>" + CELL.pattern() + "</td>",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
        JSONObject data = new JSONObject();
        Matcher m = p.matcher(page);
        while (m.find()) {
            String key = rstripColon(stripTags(m.group(1)));
            String value = stripTags(m.group(2));
            data.put(key, DIGITS_ONLY.matcher(value).matches() ? (Object) parseLongSafe(value) : value);
        }
        return data;
    }

    private static final Pattern MEASURE = Pattern.compile("^(-?\\d+(?:\\.\\d+)?)\\s*(.*)$");

    public JSONObject ponStatus() throws RouterError, JSONException {
        JSONObject parsed = new JSONObject();
        for (Map.Entry<String, String> e : kvTable(get("/admin/status_pon.asp")).entrySet()) {
            Matcher m = MEASURE.matcher(e.getValue());
            if (m.matches()) {
                JSONObject v = new JSONObject();
                v.put("value", Double.parseDouble(m.group(1)));
                v.put("unit", m.group(2).trim());
                parsed.put(e.getKey(), v);
            } else {
                parsed.put(e.getKey(), e.getValue());
            }
        }
        return parsed;
    }

    public JSONObject system() throws RouterError, JSONException {
        String page = get("/admin/status.asp");
        LinkedHashMap<String, String> info = kvTable(page);
        // часть подписей в info-таблице лежит в <td><b>…</b></td>, а не в <th>
        Pattern pair = Pattern.compile(
                "<td[^>]*>" + CELL.pattern() + "</td>\\s*<td[^>]*>" + CELL.pattern() + "</td>",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
        Matcher pm = pair.matcher(page);
        while (pm.find()) {
            String label = pm.group(1);
            if (label.toLowerCase(Locale.US).contains("<b>")) {
                info.putIfAbsent(stripTags(label), stripTags(pm.group(2)));
            }
        }

        // У Boa половина строк идёт без тега <tr>, поэтому «нарезаем» таблицы
        // по всем ячейкам подряд, а не по строкам.
        Pattern cellP = Pattern.compile("<td[^>]*>" + CELL.pattern() + "</td>",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
        List<String> cells = new ArrayList<>();
        Matcher cm = cellP.matcher(page);
        while (cm.find()) cells.add(stripTags(cm.group(1)));

        JSONArray wifi = new JSONArray();
        for (List<String> r : tableRows(cells, ssidStarts(), 7)) {
            JSONObject o = new JSONObject();
            o.put("ssid", r.get(0));
            o.put("band", r.get(1));
            o.put("channel", r.get(2));
            o.put("bandwidth", r.get(3));
            o.put("encryption", r.get(4));
            o.put("standards", r.get(5));
            o.put("clients", r.get(6));
            wifi.put(o);
        }
        Set<String> lanStarts = new LinkedHashSet<>(Arrays.asList("LAN1", "LAN2", "LAN3", "LAN4"));
        JSONArray lan = new JSONArray();
        for (List<String> r : tableRows(cells, lanStarts, 4)) {
            JSONObject o = new JSONObject();
            o.put("name", r.get(0));
            o.put("status", r.get(1));
            o.put("speed", r.get(2));
            o.put("mode", r.get(3));
            lan.put(o);
        }
        Set<String> wanStarts = new LinkedHashSet<>(Arrays.asList("HSI", "nas0_1"));
        JSONArray wan = new JSONArray();
        for (List<String> r : tableRows(cells, wanStarts, 9)) {
            JSONObject o = new JSONObject();
            o.put("iface", r.get(0));
            o.put("vlan", r.get(1));
            o.put("mac", r.get(2));
            o.put("type", r.get(3));
            o.put("protocol", r.get(4));
            o.put("ip", r.get(5));
            o.put("gateway", r.get(6));
            o.put("dns", r.get(7));
            o.put("status", r.get(8));
            wan.put(o);
        }

        JSONObject infoJson = new JSONObject();
        for (Map.Entry<String, String> e : info.entrySet()) infoJson.put(e.getKey(), e.getValue());

        JSONObject out = new JSONObject();
        out.put("info", infoJson);
        out.put("wifi", wifi);
        out.put("wan", wan);
        out.put("lan", lan);
        out.put("uptime", info.getOrDefault("Время работы", ""));
        out.put("model", info.getOrDefault("Модель", ""));
        out.put("vendor", info.getOrDefault("Производитель", ""));
        out.put("firmware", info.getOrDefault("Версия ПО", ""));
        out.put("serial", info.getOrDefault("Серийный номер", ""));
        return out;
    }

    private static Set<String> ssidStarts() {
        Set<String> s = new LinkedHashSet<>();
        for (int i = 1; i <= 8; i++) s.add("SSID" + i);
        return s;
    }

    private static List<List<String>> tableRows(List<String> cells, Set<String> starts, int width) {
        List<List<String>> out = new ArrayList<>();
        for (int i = 0; i < cells.size(); i++) {
            if (starts.contains(cells.get(i)) && cells.size() - i >= width) {
                out.add(new ArrayList<>(cells.subList(i, i + width)));
            }
        }
        return out;
    }

    public JSONArray arp() throws RouterError, JSONException {
        String page = get("/admin/arptable.asp");
        Pattern p = Pattern.compile(
                "<td>\\s*([0-9.]+)\\s*</td>\\s*<td>\\s*([0-9a-fA-F:-]+)\\s*</td>");
        JSONArray rows = new JSONArray();
        Matcher m = p.matcher(page);
        while (m.find()) {
            JSONObject o = new JSONObject();
            o.put("ip", m.group(1));
            o.put("mac", m.group(2).replace('-', ':').toLowerCase(Locale.US));
            rows.put(o);
        }
        return rows;
    }

    /** Собирает всё, что нужно приложению, за один проход. */
    public JSONObject snapshot() throws RouterError, JSONException {
        JSONObject out = new JSONObject();
        JSONArray devices = new JSONArray();
        for (JSONObject d : devices()) devices.put(d);
        out.put("devices", devices);
        out.put("ports", ports());
        JSONArray ifaces = new JSONArray();
        for (JSONObject r : interfaces()) ifaces.put(r);
        out.put("interfaces", ifaces);
        out.put("pon_stats", ponStats());
        out.put("pon_status", ponStatus());
        out.put("system", system());
        out.put("arp", arp());
        return out;
    }

    // ------------------------------------------------------------ клиенты

    static JSONObject normalizeClient(JSONObject client) throws JSONException {
        Object numportRaw = client.opt("numport");
        Integer numport = (numportRaw instanceof Number) ? ((Number) numportRaw).intValue() : null;

        String connection;
        String kind;
        if (numport != null && (numport == WIFI_2G || numport == WIFI_5G)) {
            connection = numport == WIFI_2G ? "2.4 ГГц" : "5 ГГц";
            kind = "wifi";
        } else if (numport != null && numport >= 1 && numport <= 4) {
            connection = "LAN" + numport;
            kind = "lan";
        } else {
            connection = "—";
            kind = "other";
        }

        Integer signal = intOrNull(client.opt("signal_strength"));
        Double txrate = doubleOrNull(client.opt("txrate"));

        JSONObject out = new JSONObject();
        out.put("name", client.optString("name", "").trim());
        out.put("mac", client.optString("mac", "").toLowerCase(Locale.US));
        out.put("ip", client.optString("ip", ""));
        out.put("numport", numport == null ? JSONObject.NULL : numport);
        out.put("connection", connection);
        out.put("kind", kind);
        out.put("txrate", txrate == null ? JSONObject.NULL : txrate);
        out.put("signal", signal == null ? JSONObject.NULL : signal);
        out.put("work_time", client.opt("work_time"));
        out.put("expired_time", client.opt("expired_time"));
        out.put("type_client", client.optString("type_client", ""));
        // Сохраняем все поля прошивки без потерь для подробного экрана устройства.
        JSONObject raw = new JSONObject();
        for (Iterator<String> it = client.keys(); it.hasNext(); ) {
            String k = it.next();
            Object v = client.opt(k);
            raw.put(k, v == null ? JSONObject.NULL : v);
        }
        out.put("raw", raw);
        return out;
    }

    static Integer intOrNull(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        if (v instanceof Number) return ((Number) v).intValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return (int) Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static Double doubleOrNull(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        if (v instanceof Number) return ((Number) v).doubleValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    static long parseLongSafe(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0L;
        }
    }
}
