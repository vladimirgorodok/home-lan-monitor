package ru.home.lanmonitor;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Держит актуальный снимок состояния роутера и историю по времени.
 * Порт routemon/collector.py.
 */
public class Monitor {

    private static final String[] IFACE_STAT_KEYS = {
            "rxpkt", "txpkt", "rxerr", "rxdrop", "txerr", "txdrop",
            "rxpkt_rate", "txpkt_rate", "reset"
    };

    private static Monitor INSTANCE;

    public static synchronized Monitor get(Context context) {
        if (INSTANCE == null) INSTANCE = new Monitor(context.getApplicationContext());
        return INSTANCE;
    }

    private final Store store;
    private final Object lock = new Object();

    private RouterClient router;
    private String routerKey;
    private JSONObject state;

    private final Map<String, long[]> prevIfaces = new HashMap<>();
    private long[] prevPon;
    private long prevTs = 0;
    private Set<String> knownMacs = new HashSet<>();
    private int pollCount = 0;

    private Monitor(Context context) {
        this.store = new Store(context);
        this.state = emptyState();
    }

    private static JSONObject emptyState() {
        JSONObject s = new JSONObject();
        try {
            s.put("connected", false);
            s.put("error", JSONObject.NULL);
            s.put("updated_at", JSONObject.NULL);
            s.put("devices", new JSONArray());
            s.put("ports", new JSONArray());
            s.put("interfaces", new JSONArray());
            s.put("pon", new JSONObject());
            s.put("system", new JSONObject());
            s.put("arp", new JSONArray());
        } catch (JSONException ignored) {
        }
        return s;
    }

    public Store store() {
        return store;
    }

    static String ifaceLabel(String name) {
        if (name == null) return "";
        switch (name) {
            case "wlan0": return "Wi-Fi 2.4 ГГц";
            case "wlan1": return "Wi-Fi 5 ГГц";
            case "nas0_1": return "TR-069 (оператор)";
            default: break;
        }
        if (name.startsWith("LAN") && name.length() > 3 && isDigits(name.substring(3))) {
            return "LAN" + name.substring(3) + " (проводной)";
        }
        if (name.startsWith("ppp0") || name.contains("ppp")) return "Интернет (PPPoE)";
        if (name.startsWith("nas0")) return "Интернет (IPoE)";
        return name;
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) if (!Character.isDigit(s.charAt(i))) return false;
        return true;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private RouterClient router() {
        JSONObject s;
        try {
            s = store.settings();
        } catch (JSONException e) {
            s = new JSONObject();
        }
        String host = s.optString("router_host", "192.168.0.1");
        String user = s.optString("router_user", "admin");
        String pass = s.optString("router_password", "");
        String key = host + "\u0000" + user + "\u0000" + pass;
        synchronized (lock) {
            if (router == null || !key.equals(routerKey)) {
                router = new RouterClient(host, user, pass);
                routerKey = key;
            }
            return router;
        }
    }

    // ------------------------------------------------------------------ опрос

    /** Один полный цикл опроса. Возвращает актуальный снимок. */
    public synchronized JSONObject poll() {
        RouterClient r = router();
        long now = System.currentTimeMillis() / 1000;
        JSONObject data;
        try {
            data = r.snapshot();
        } catch (Exception e) {
            synchronized (lock) {
                try {
                    // как в Python-версии: показания не стираем — приложение
                    // продолжает показывать последние известные данные, а в
                    // шапке появляется причина (например, «роутер занят»)
                    state.put("connected", false);
                    state.put("error", e.getMessage() == null ? "ошибка" : e.getMessage());
                    state.put("updated_at", now);
                } catch (JSONException ignored) {
                }
            }
            return snapshotWithNotes();
        }

        try {
            JSONArray interfaces = rateInterfaces(data.getJSONArray("interfaces"), now);
            JSONObject pon = ratePon(data.optJSONObject("pon_stats"), now);
            JSONArray devices = enrichDevices(data.getJSONArray("devices"), interfaces, now, orArray(data.optJSONArray("arp")));

            JSONObject fresh = new JSONObject();
            fresh.put("connected", true);
            fresh.put("error", JSONObject.NULL);
            fresh.put("updated_at", now);
            fresh.put("devices", devices);
            fresh.put("ports", orArray(data.optJSONArray("ports")));
            fresh.put("interfaces", interfaces);
            JSONObject ponObj = new JSONObject();
            ponObj.put("stats", orObject(data.optJSONObject("pon_stats")));
            ponObj.put("status", orObject(data.optJSONObject("pon_status")));
            ponObj.put("rates", pon);
            fresh.put("pon", ponObj);
            fresh.put("system", orObject(data.optJSONObject("system")));
            fresh.put("arp", orArray(data.optJSONArray("arp")));

            synchronized (lock) {
                state = fresh;
                prevTs = now;
            }

            storeHistory(now, interfaces, data);
            trackDevices(devices, now);

            pollCount++;
            if (pollCount % 500 == 0) {
                store.prune(RouterClient.parseIntSafe(store.getSetting("history_days", "30")));
            }
        } catch (Exception e) {
            synchronized (lock) {
                try {
                    state.put("connected", false);
                    state.put("error", "Ошибка разбора данных роутера: " + e.getMessage());
                    state.put("updated_at", now);
                } catch (JSONException ignored) {
                }
            }
        }
        return snapshotWithNotes();
    }

    private static JSONArray orArray(JSONArray a) {
        return a == null ? new JSONArray() : a;
    }

    private static JSONObject orObject(JSONObject o) {
        return o == null ? new JSONObject() : o;
    }

    // ------------------------------------------------------------- заметки

    /** Подставляет свежие заметки в готовый снимок. */
    public JSONObject snapshotWithNotes() {
        JSONObject base;
        synchronized (lock) {
            base = copy(state);
        }
        try {
            JSONObject notes = store.notes();
            JSONArray devices = base.optJSONArray("devices");
            JSONArray out = new JSONArray();
            if (devices != null) {
                for (int i = 0; i < devices.length(); i++) {
                    JSONObject d = devices.getJSONObject(i);
                    String mac = d.optString("mac", "");
                    JSONObject note = notes.optJSONObject(mac);
                    String name = note != null ? note.optString("name", "") : "";
                    String text = note != null ? note.optString("note", "") : "";
                    JSONObject o = copy(d);
                    o.put("note_name", name);
                    o.put("note_text", text);
                    o.put("has_note", !name.isEmpty() || !text.isEmpty());
                    out.put(o);
                }
            }
            base.put("devices", out);
        } catch (JSONException ignored) {
        }
        return base;
    }

    private static JSONObject copy(JSONObject o) {
        try {
            return new JSONObject(o.toString());
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    // ------------------------------------------------------------ вычисления

    private JSONArray rateInterfaces(JSONArray rows, long now) throws JSONException {
        long interval = prevTs > 0 ? now - prevTs : 0;
        JSONArray out = new JSONArray();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String name = row.getString("iface");
            long rxpkt = row.optLong("rxpkt");
            long txpkt = row.optLong("txpkt");
            long[] prev = prevIfaces.get(name);
            double rxRate = 0, txRate = 0;
            if (prev != null && interval > 0) {
                rxRate = Math.max(0, rxpkt - prev[0]) / (double) interval;
                txRate = Math.max(0, txpkt - prev[1]) / (double) interval;
            }
            prevIfaces.put(name, new long[]{rxpkt, txpkt});

            JSONObject o = copy(row);
            o.put("label", ifaceLabel(name));
            o.put("rxpkt_rate", round2(rxRate));
            o.put("txpkt_rate", round2(txRate));
            // счётчики могли сброситься (перезагрузка роутера)
            o.put("reset", prev != null && rxpkt < prev[0]);
            out.put(o);
        }
        return out;
    }

    private JSONObject ratePon(JSONObject stats, long now) throws JSONException {
        JSONObject empty = new JSONObject();
        if (stats == null) return empty;
        Object txObj = stats.opt("Отправлено байт");
        Object rxObj = stats.opt("Получено байт");
        if (!(txObj instanceof Number) || !(rxObj instanceof Number)) return empty;

        long tx = ((Number) txObj).longValue();
        long rx = ((Number) rxObj).longValue();
        long interval = prevTs > 0 ? now - prevTs : 0;
        double txRate = 0, rxRate = 0;
        if (prevPon != null && interval > 0) {
            txRate = Math.max(0, tx - prevPon[0]) / (double) interval;
            rxRate = Math.max(0, rx - prevPon[1]) / (double) interval;
        }
        prevPon = new long[]{tx, rx};

        JSONObject rates = new JSONObject();
        rates.put("tx_bps", round2(txRate));
        rates.put("rx_bps", round2(rxRate));
        rates.put("tx_bytes", tx);
        rates.put("rx_bytes", rx);
        return rates;
    }

    private JSONArray enrichDevices(JSONArray devices, JSONArray interfaces, long now, JSONArray arp) throws JSONException {
        JSONObject notes = store.notes();
        JSONObject states = store.deviceStates();

        Map<String, JSONObject> arpByMac = new HashMap<>();
        for (int i = 0; i < arp.length(); i++) {
            JSONObject row = arp.optJSONObject(i);
            if (row == null) continue;
            String mac = row.optString("mac", "").toLowerCase(Locale.US);
            if (!mac.isEmpty()) arpByMac.put(mac, row);
        }

        Map<String, JSONObject> byIface = new HashMap<>();
        for (int i = 0; i < interfaces.length(); i++) {
            JSONObject r = interfaces.getJSONObject(i);
            byIface.put(r.getString("iface"), r);
        }

        // клиенты на каждом радио — для оценки доли (радио-трафик общий)
        Map<String, List<JSONObject>> radioClients = new HashMap<>();
        radioClients.put("wlan0", new ArrayList<JSONObject>());
        radioClients.put("wlan1", new ArrayList<JSONObject>());
        for (int i = 0; i < devices.length(); i++) {
            JSONObject d = devices.getJSONObject(i);
            if ("wifi".equals(d.optString("kind"))) {
                String radio = d.optInt("numport") == RouterClient.WIFI_2G ? "wlan0" : "wlan1";
                d.put("radio", radio);
                radioClients.get(radio).add(d);
            }
        }

        JSONArray result = new JSONArray();
        for (int i = 0; i < devices.length(); i++) {
            JSONObject device = devices.getJSONObject(i);
            String mac = device.getString("mac");
            JSONObject note = notes.optJSONObject(mac);
            JSONObject st = states.optJSONObject(mac);

            Long firstSeen = longOrNull(st, "first_seen");
            Long lastSeenState = longOrNull(st, "last_seen");
            long base = lastSeenState != null ? lastSeenState : now;
            long onlineSecs = (st != null ? st.optLong("online_secs", 0) : 0) + Math.max(0, now - base);
            long sessions = st != null ? st.optLong("sessions", 1) : 1;
            long seenCount = st != null ? st.optLong("seen_count", 0) : 0;

            JSONObject traffic = trafficFor(device, byIface, radioClients);

            JSONObject o = copy(device);
            putNote(o, note);
            o.put("traffic", traffic == null ? JSONObject.NULL : traffic);
            o.put("first_seen", firstSeen == null ? JSONObject.NULL : firstSeen);
            o.put("last_seen", base);
            o.put("online_secs", onlineSecs);
            o.put("sessions", sessions);
            o.put("seen_count", seenCount);
            JSONObject arpMatch = arpByMac.get(mac.toLowerCase(Locale.US));
            o.put("arp_match", arpMatch == null ? JSONObject.NULL : arpMatch);
            o.put("online", true);
            result.put(o);
        }

        // устройства, которые мы знаем, но сейчас не в сети
        Set<String> onlineMacs = new HashSet<>();
        for (int i = 0; i < devices.length(); i++) onlineMacs.add(devices.getJSONObject(i).getString("mac"));
        for (Iterator<String> it = states.keys(); it.hasNext(); ) {
            String mac = it.next();
            if (onlineMacs.contains(mac)) continue;
            JSONObject st = states.getJSONObject(mac);
            long lastSeen = st.isNull("last_seen") ? 0 : st.optLong("last_seen", 0);
            if (now - lastSeen <= 600) continue;   // молчит больше 10 минут — оффлайн
            JSONObject note = notes.optJSONObject(mac);
            JSONObject o = new JSONObject();
            o.put("name", st.optString("last_name", ""));
            o.put("mac", mac);
            o.put("ip", st.optString("last_ip", ""));
            o.put("numport", JSONObject.NULL);
            String conn = st.optString("last_conn", "");
            o.put("connection", conn.isEmpty() ? "—" : conn);
            o.put("kind", "other");
            o.put("txrate", JSONObject.NULL);
            o.put("signal", JSONObject.NULL);
            o.put("work_time", JSONObject.NULL);
            o.put("expired_time", JSONObject.NULL);
            o.put("type_client", "");
            putNote(o, note);
            o.put("traffic", JSONObject.NULL);
            JSONObject arpMatch = arpByMac.get(mac.toLowerCase(Locale.US));
            o.put("arp_match", arpMatch == null ? JSONObject.NULL : arpMatch);
            JSONObject raw = new JSONObject();
            raw.put("name", st.optString("last_name", ""));
            raw.put("mac", mac);
            raw.put("ip", st.optString("last_ip", ""));
            raw.put("connection", conn);
            o.put("raw", raw);
            o.put("first_seen", st.isNull("first_seen") ? JSONObject.NULL : st.optLong("first_seen", 0));
            o.put("last_seen", lastSeen);
            o.put("online_secs", st.optLong("online_secs", 0));
            o.put("sessions", st.optLong("sessions", 0));
            o.put("seen_count", st.optLong("seen_count", 0));
            o.put("online", false);
            result.put(o);
        }
        return result;
    }

    private static void putNote(JSONObject target, JSONObject note) throws JSONException {
        String name = note != null ? note.optString("name", "") : "";
        String text = note != null ? note.optString("note", "") : "";
        target.put("note_name", name);
        target.put("note_text", text);
        target.put("has_note", !name.isEmpty() || !text.isEmpty());
    }

    private static JSONObject trafficStats(JSONObject row) throws JSONException {
        JSONObject stats = new JSONObject();
        for (String key : IFACE_STAT_KEYS) {
            Object v = row.opt(key);
            stats.put(key, v == null ? JSONObject.NULL : v);
        }
        return stats;
    }

    private static Long longOrNull(JSONObject o, String key) {
        if (o == null || !o.has(key) || o.isNull(key)) return null;
        return o.optLong(key, 0);
    }

    private JSONObject trafficFor(JSONObject device, Map<String, JSONObject> byIface,
                                  Map<String, List<JSONObject>> radioClients) throws JSONException {
        String kind = device.optString("kind");
        if ("lan".equals(kind)) {
            String iface = "LAN" + device.optInt("numport");
            JSONObject row = byIface.get(iface);
            if (row == null) return null;
            JSONObject t = new JSONObject();
            t.put("shared", false);
            t.put("exact", true);
            t.put("scope", "exact_port");
            t.put("iface", iface);
            t.put("label", row.optString("label"));
            t.put("rxpkt_rate", row.optDouble("rxpkt_rate", 0));
            t.put("txpkt_rate", row.optDouble("txpkt_rate", 0));
            t.put("stats", trafficStats(row));
            return t;
        }
        if ("wifi".equals(kind)) {
            String radio = device.optString("radio");
            JSONObject row = byIface.get(radio);
            if (row == null) return null;
            List<JSONObject> peers = radioClients.get(radio);
            double totalRate = 0;
            if (peers != null) for (JSONObject p : peers) totalRate += p.optDouble("txrate", 0);
            if (totalRate == 0) totalRate = 1;
            double share = device.optDouble("txrate", 0) / totalRate;
            JSONObject t = new JSONObject();
            t.put("shared", true);
            t.put("exact", false);
            t.put("scope", "shared_radio");
            t.put("iface", radio);
            t.put("label", row.optString("label"));
            t.put("rxpkt_rate", row.optDouble("rxpkt_rate", 0));
            t.put("txpkt_rate", row.optDouble("txpkt_rate", 0));
            t.put("stats", trafficStats(row));
            t.put("radio_clients", peers == null ? 0 : peers.size());
            t.put("radio_total_txrate", round2(totalRate));
            t.put("estimate_share", round3(share));
            t.put("estimate_rxpkt_rate", round2(row.optDouble("rxpkt_rate", 0) * share));
            t.put("estimate_txpkt_rate", round2(row.optDouble("txpkt_rate", 0) * share));
            return t;
        }
        return null;
    }

    // ------------------------------------------------------------- хранение

    private void storeHistory(long now, JSONArray interfaces, JSONObject data) {
        try {
            store.addHistory(now, interfaces);
            JSONObject pon = data.optJSONObject("pon_stats");
            if (pon != null) {
                Object tx = pon.opt("Отправлено байт");
                Object rx = pon.opt("Получено байт");
                if (tx instanceof Number && rx instanceof Number) {
                    store.addPonHistory(now, ((Number) tx).longValue(), ((Number) rx).longValue());
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void trackDevices(JSONArray devices, long now) throws JSONException {
        int interval = RouterClient.parseIntSafe(store.getSetting("poll_interval", "30"));
        Set<String> current = new HashSet<>();
        for (int i = 0; i < devices.length(); i++) {
            JSONObject d = devices.getJSONObject(i);
            if (!d.optBoolean("online", false)) continue;
            current.add(d.getString("mac"));
            store.touchDevice(d, now, interval);
        }
        if (!knownMacs.isEmpty()) {
            for (String mac : current) {
                if (knownMacs.contains(mac)) continue;
                JSONObject dev = findOnline(devices, mac);
                if (dev != null) store.addEvent("online", mac, label(dev), "Устройство подключилось");
            }
            for (String mac : knownMacs) {
                if (current.contains(mac)) continue;
                store.addEvent("offline", mac, mac, "Устройство отключилось");
            }
        }
        knownMacs = current;
    }

    private static JSONObject findOnline(JSONArray devices, String mac) throws JSONException {
        for (int i = 0; i < devices.length(); i++) {
            JSONObject d = devices.getJSONObject(i);
            if (mac.equals(d.optString("mac"))) return d;
        }
        return null;
    }

    private static String label(JSONObject device) {
        String noteName = device.optString("note_name", "");
        if (!noteName.isEmpty()) return noteName;
        String name = device.optString("name", "");
        if (!name.isEmpty()) return name;
        return device.optString("mac", "");
    }

    /** Короткая сводка для уведомления. */
    public String statusLine() {
        JSONObject s;
        synchronized (lock) {
            s = copy(state);
        }
        if (s.optBoolean("connected", false)) {
            int online = 0;
            JSONArray devices = s.optJSONArray("devices");
            if (devices != null) {
                for (int i = 0; i < devices.length(); i++) {
                    if (devices.optJSONObject(i) != null && devices.optJSONObject(i).optBoolean("online", false)) online++;
                }
            }
            return "На связи · устройств онлайн: " + online;
        }
        String err = s.isNull("error") ? "" : s.optString("error", "");
        return err.isEmpty() ? "Нет связи с роутером" : err;
    }

    public boolean isPaused() {
        return "1".equals(store.getSetting("paused", "0"));
    }

    public int pollInterval() {
        int v = RouterClient.parseIntSafe(store.getSetting("poll_interval", "30"));
        return Math.max(5, v);
    }
}
