package ru.home.lanmonitor;

import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Мост «веб-интерфейс ↔ нативный код»: повторяет REST-API Python-сервера,
 * чтобы готовый интерфейс (web/) работал в приложении без изменений.
 */
public class Bridge {

    private final Monitor monitor;

    public Bridge(Monitor monitor) {
        this.monitor = monitor;
    }

    @JavascriptInterface
    public String request(String path, String method, String body) {
        try {
            String m = method == null ? "GET" : method.toUpperCase(Locale.US);
            JSONObject result = handle(path == null ? "/" : path, m, body == null ? "" : body);
            return result.toString();
        } catch (Throwable t) {
            String msg = t.getMessage();
            if (msg == null || msg.isEmpty()) msg = t.getClass().getSimpleName();
            try {
                return new JSONObject().put("__error", msg).toString();
            } catch (JSONException e) {
                return "{\"__error\":\"ошибка\"}";
            }
        }
    }

    private JSONObject handle(String path, String method, String body) throws Exception {
        String pathname = path;
        String query = "";
        int q = path.indexOf('?');
        if (q >= 0) {
            pathname = path.substring(0, q);
            query = path.substring(q + 1);
        }
        Map<String, String> params = parseQuery(query);
        Store store = monitor.store();

        if ("GET".equals(method)) {
            switch (pathname) {
                case "/api/snapshot": {
                    JSONObject snap = monitor.snapshotWithNotes();
                    snap.put("settings", publicSettings(store));
                    return snap;
                }
                case "/api/settings":
                    return publicSettings(store);
                case "/api/notes": {
                    JSONObject notes = store.notes();
                    JSONArray items = new JSONArray();
                    for (Iterator<String> it = notes.keys(); it.hasNext(); ) {
                        items.put(notes.getJSONObject(it.next()));
                    }
                    return new JSONObject().put("items", items);
                }
                case "/api/events": {
                    int limit = intParam(params, "limit", 100);
                    return new JSONObject().put("items", store.events(limit, params.get("mac")));
                }
                case "/api/history": {
                    String iface = params.get("iface");
                    int minutes = intParam(params, "minutes", 60);
                    return new JSONObject().put("items", store.history(iface, minutes));
                }
                case "/api/pon/history": {
                    int minutes = intParam(params, "minutes", 1440);
                    return new JSONObject().put("items", store.ponHistory(minutes));
                }
                case "/api/export":
                    return store.exportJson();
                default:
                    return apiError("Неизвестный запрос: " + pathname);
            }
        }

        JSONObject payload;
        try {
            payload = body.isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (JSONException e) {
            payload = new JSONObject();
        }

        switch (pathname) {
            case "/api/notes": {
                String mac = payload.optString("mac", "");
                String name = payload.optString("name", "");
                String note = payload.optString("note", "");
                store.setNote(mac, name, note);
                JSONObject out = new JSONObject();
                out.put("mac", mac.toLowerCase(Locale.US));
                out.put("name", name);
                out.put("note", note);
                return out;
            }
            case "/api/notes/delete": {
                store.deleteNote(payload.optString("mac", ""));
                return new JSONObject().put("ok", true);
            }
            case "/api/settings": {
                List<String> changed = new ArrayList<>();
                boolean reconnect = false;
                for (String key : new String[]{"router_host", "router_user", "router_password",
                        "poll_interval", "history_days", "paused"}) {
                    if (!payload.has(key)) continue;
                    String value = payload.optString(key, "");
                    if (key.equals("router_password") && value.isEmpty()) continue;
                    store.setSetting(key, value);
                    changed.add(key);
                    if (key.startsWith("router_")) reconnect = true;
                }
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("changed", new JSONArray(changed));
                out.put("will_reconnect", reconnect);
                return out;
            }
            case "/api/refresh": {
                monitor.poll();
                JSONObject snap = monitor.snapshotWithNotes();
                snap.put("settings", publicSettings(store));
                return snap;
            }
            case "/api/import": {
                int n = store.importJson(payload);
                return new JSONObject().put("notes", n);
            }
            default:
                return apiError("Неизвестный запрос: " + pathname);
        }
    }

    /** Настройки без пароля роутера. */
    private static JSONObject publicSettings(Store store) throws JSONException {
        JSONObject s = store.settings();
        s.remove("router_password");
        return s;
    }

    private static JSONObject apiError(String message) throws JSONException {
        return new JSONObject().put("__error", message);
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new HashMap<>();
        if (query == null || query.isEmpty()) return out;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            try {
                String k = eq >= 0 ? pair.substring(0, eq) : pair;
                String v = eq >= 0 ? pair.substring(eq + 1) : "";
                out.put(URLDecoder.decode(k, "UTF-8"), URLDecoder.decode(v, "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static int intParam(Map<String, String> params, String key, int def) {
        String v = params.get(key);
        if (v == null) return def;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
