package ru.home.lanmonitor;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Локальное хранилище: заметки, настройки, история, события.
 * Порт routemon/store.py на SQLite (без UPSERT — совместимо с Android 8+).
 */
public class Store extends SQLiteOpenHelper {

    private static final String DB_NAME = "home-lan-monitor.db";
    private static final int DB_VERSION = 1;

    private static final String[] SCHEMA = {
        "CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT)",
        "CREATE TABLE IF NOT EXISTS notes (mac TEXT PRIMARY KEY, name TEXT DEFAULT '', "
                + "note TEXT DEFAULT '', updated_at INTEGER)",
        "CREATE TABLE IF NOT EXISTS devices (mac TEXT PRIMARY KEY, first_seen INTEGER, "
                + "last_seen INTEGER, online_secs INTEGER DEFAULT 0, sessions INTEGER DEFAULT 0, "
                + "last_ip TEXT, last_name TEXT, last_conn TEXT, seen_count INTEGER DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS events (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, "
                + "kind TEXT, mac TEXT, label TEXT, message TEXT)",
        "CREATE TABLE IF NOT EXISTS history (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, "
                + "iface TEXT, rxpkt INTEGER, txpkt INTEGER, rxpkt_rate REAL, txpkt_rate REAL)",
        "CREATE TABLE IF NOT EXISTS pon_history (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, "
                + "tx_bytes INTEGER, rx_bytes INTEGER)",
        "CREATE INDEX IF NOT EXISTS idx_history_ts ON history(ts)",
        "CREATE INDEX IF NOT EXISTS idx_pon_ts ON pon_history(ts)",
        "CREATE INDEX IF NOT EXISTS idx_events_ts ON events(ts)",
    };

    private static final String[][] DEFAULTS = {
        {"router_host", "192.168.0.1"},
        {"router_user", "admin"},
        {"router_password", ""},
        {"poll_interval", "30"},
        {"history_days", "30"},
        {"paused", "0"},
    };

    public Store(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        for (String stmt : SCHEMA) db.execSQL(stmt);
        for (String[] kv : DEFAULTS) {
            db.execSQL("INSERT OR IGNORE INTO settings(key, value) VALUES(?, ?)", kv);
        }
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // схема добавляется только целиком; при обновлении создаём недостающее
        for (String stmt : SCHEMA) db.execSQL(stmt);
    }

    // ------------------------------------------------------------ настройки

    public synchronized String getSetting(String key, String def) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT value FROM settings WHERE key = ?", new String[]{key})) {
            return c.moveToFirst() ? c.getString(0) : def;
        }
    }

    public synchronized void setSetting(String key, String value) {
        ContentValues cv = new ContentValues();
        cv.put("key", key);
        cv.put("value", value == null ? "" : value);
        getWritableDatabase().insertWithOnConflict("settings", null, cv,
                SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized JSONObject settings() throws JSONException {
        JSONObject out = new JSONObject();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT key, value FROM settings", null)) {
            while (c.moveToNext()) out.put(c.getString(0), c.getString(1));
        }
        return out;
    }

    // --------------------------------------------------------------- заметки

    public synchronized JSONObject notes() throws JSONException {
        JSONObject out = new JSONObject();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT mac, name, note, updated_at FROM notes", null)) {
            while (c.moveToNext()) {
                JSONObject n = new JSONObject();
                n.put("mac", c.getString(0));
                n.put("name", c.isNull(1) ? "" : c.getString(1));
                n.put("note", c.isNull(2) ? "" : c.getString(2));
                n.put("updated_at", c.getLong(3));
                out.put(c.getString(0), n);
            }
        }
        return out;
    }

    public synchronized void setNote(String mac, String name, String note) {
        ContentValues cv = new ContentValues();
        cv.put("mac", mac == null ? "" : mac.toLowerCase());
        cv.put("name", name == null ? "" : name);
        cv.put("note", note == null ? "" : note);
        cv.put("updated_at", System.currentTimeMillis() / 1000);
        getWritableDatabase().insertWithOnConflict("notes", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized void deleteNote(String mac) {
        getWritableDatabase().delete("notes", "mac = ?",
                new String[]{mac == null ? "" : mac.toLowerCase()});
    }

    // -------------------------------------------------------------- устройства

    /** Отмечает устройство онлайн; ведёт учёт сессий и времени в сети. */
    public synchronized void touchDevice(JSONObject client, long now, int gap) throws JSONException {
        String mac = client.getString("mac");
        String ip = client.optString("ip", "");
        String name = client.optString("name", "");
        String conn = client.optString("connection", "");
        SQLiteDatabase db = getWritableDatabase();

        long lastSeen = now, firstSeen = now, onlineSecs = 0, sessions = 0, seen = 0;
        boolean exists = false;
        try (Cursor c = db.rawQuery(
                "SELECT last_seen, first_seen, online_secs, sessions, seen_count FROM devices WHERE mac = ?",
                new String[]{mac})) {
            if (c.moveToFirst()) {
                exists = true;
                lastSeen = c.isNull(0) ? now : c.getLong(0);
                firstSeen = c.isNull(1) ? now : c.getLong(1);
                onlineSecs = c.isNull(2) ? 0 : c.getLong(2);
                sessions = c.isNull(3) ? 0 : c.getLong(3);
                seen = c.isNull(4) ? 0 : c.getLong(4);
            }
        }

        ContentValues cv = new ContentValues();
        cv.put("mac", mac);
        cv.put("first_seen", firstSeen);
        cv.put("last_seen", now);
        cv.put("last_ip", ip);
        cv.put("last_name", name);
        cv.put("last_conn", conn);
        if (!exists) {
            cv.put("online_secs", 0);
            cv.put("sessions", 1);
            cv.put("seen_count", 1);
        } else {
            // если устройство не видели дольше двух интервалов — это новая сессия
            if (now - lastSeen > (long) gap * 2) sessions += 1;
            else onlineSecs += Math.max(0, now - lastSeen);
            cv.put("online_secs", onlineSecs);
            cv.put("sessions", sessions);
            cv.put("seen_count", seen + 1);
        }
        db.insertWithOnConflict("devices", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized JSONObject deviceStates() throws JSONException {
        JSONObject out = new JSONObject();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT mac, first_seen, last_seen, online_secs, sessions, last_ip, last_name, "
                        + "last_conn, seen_count FROM devices", null)) {
            while (c.moveToNext()) {
                JSONObject d = new JSONObject();
                d.put("mac", c.getString(0));
                d.put("first_seen", c.isNull(1) ? JSONObject.NULL : c.getLong(1));
                d.put("last_seen", c.isNull(2) ? JSONObject.NULL : c.getLong(2));
                d.put("online_secs", c.isNull(3) ? 0 : c.getLong(3));
                d.put("sessions", c.isNull(4) ? 0 : c.getLong(4));
                d.put("last_ip", c.isNull(5) ? "" : c.getString(5));
                d.put("last_name", c.isNull(6) ? "" : c.getString(6));
                d.put("last_conn", c.isNull(7) ? "" : c.getString(7));
                d.put("seen_count", c.isNull(8) ? 0 : c.getLong(8));
                out.put(c.getString(0), d);
            }
        }
        return out;
    }

    // ----------------------------------------------------------------- события

    public synchronized void addEvent(String kind, String mac, String label, String message) {
        ContentValues cv = new ContentValues();
        cv.put("ts", System.currentTimeMillis() / 1000);
        cv.put("kind", kind);
        cv.put("mac", mac);
        cv.put("label", label);
        cv.put("message", message);
        getWritableDatabase().insert("events", null, cv);
    }

    public synchronized JSONArray events(int limit) throws JSONException {
        return events(limit, null);
    }

    public synchronized JSONArray events(int limit, String mac) throws JSONException {
        JSONArray out = new JSONArray();
        int n = Math.max(1, Math.min(limit, 5000));
        String where = (mac == null || mac.isEmpty()) ? "" : "WHERE lower(mac)=lower(?) ";
        String[] args = (mac == null || mac.isEmpty()) ? null : new String[]{mac};
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id, ts, kind, mac, label, message FROM events " + where + "ORDER BY ts DESC LIMIT " + n,
                args)) {
            while (c.moveToNext()) {
                JSONObject e = new JSONObject();
                e.put("id", c.getLong(0));
                e.put("ts", c.getLong(1));
                e.put("kind", c.isNull(2) ? "" : c.getString(2));
                e.put("mac", c.isNull(3) ? "" : c.getString(3));
                e.put("label", c.isNull(4) ? "" : c.getString(4));
                e.put("message", c.isNull(5) ? "" : c.getString(5));
                out.put(e);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- история

    public synchronized void addHistory(long ts, JSONArray rows) throws JSONException {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.getJSONObject(i);
                ContentValues cv = new ContentValues();
                cv.put("ts", ts);
                cv.put("iface", r.getString("iface"));
                cv.put("rxpkt", r.optLong("rxpkt"));
                cv.put("txpkt", r.optLong("txpkt"));
                cv.put("rxpkt_rate", r.optDouble("rxpkt_rate", 0));
                cv.put("txpkt_rate", r.optDouble("txpkt_rate", 0));
                db.insert("history", null, cv);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized JSONArray history(String iface, int minutes) throws JSONException {
        long since = System.currentTimeMillis() / 1000 - (long) minutes * 60;
        String sql = "SELECT ts, iface, rxpkt_rate, txpkt_rate FROM history WHERE ts >= ?";
        String[] args = iface != null && !iface.isEmpty()
                ? new String[]{String.valueOf(since), iface}
                : new String[]{String.valueOf(since)};
        if (iface != null && !iface.isEmpty()) sql += " AND iface = ?";
        sql += " ORDER BY ts ASC";
        JSONArray out = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(sql, args)) {
            while (c.moveToNext()) {
                JSONObject r = new JSONObject();
                r.put("ts", c.getLong(0));
                r.put("iface", c.isNull(1) ? "" : c.getString(1));
                r.put("rxpkt_rate", c.isNull(2) ? 0 : c.getDouble(2));
                r.put("txpkt_rate", c.isNull(3) ? 0 : c.getDouble(3));
                out.put(r);
            }
        }
        return out;
    }

    public synchronized void addPonHistory(long ts, long txBytes, long rxBytes) {
        ContentValues cv = new ContentValues();
        cv.put("ts", ts);
        cv.put("tx_bytes", txBytes);
        cv.put("rx_bytes", rxBytes);
        getWritableDatabase().insert("pon_history", null, cv);
    }

    public synchronized JSONArray ponHistory(int minutes) throws JSONException {
        long since = System.currentTimeMillis() / 1000 - (long) minutes * 60;
        JSONArray out = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT ts, tx_bytes, rx_bytes FROM pon_history WHERE ts >= ? ORDER BY ts ASC",
                new String[]{String.valueOf(since)})) {
            while (c.moveToNext()) {
                JSONObject r = new JSONObject();
                r.put("ts", c.getLong(0));
                r.put("tx_bytes", c.isNull(1) ? 0 : c.getLong(1));
                r.put("rx_bytes", c.isNull(2) ? 0 : c.getLong(2));
                out.put(r);
            }
        }
        return out;
    }

    public synchronized void prune(int days) {
        long cutoff = System.currentTimeMillis() / 1000 - (long) days * 86400;
        SQLiteDatabase db = getWritableDatabase();
        db.delete("history", "ts < ?", new String[]{String.valueOf(cutoff)});
        db.delete("pon_history", "ts < ?", new String[]{String.valueOf(cutoff)});
        db.delete("events", "ts < ?", new String[]{String.valueOf(cutoff)});
    }

    // -------------------------------------------------------------- экспорт

    public synchronized JSONObject exportJson() throws JSONException {
        JSONArray notes = new JSONArray();
        for (Map.Entry<String, JSONObject> e : mapOf(notes()).entrySet()) notes.put(e.getValue());

        JSONObject publicSettings = settings();
        publicSettings.remove("router_password");

        JSONObject out = new JSONObject();
        out.put("notes", notes);
        out.put("settings", publicSettings);
        out.put("exported_at", System.currentTimeMillis() / 1000);
        return out;
    }

    private static LinkedHashMap<String, JSONObject> mapOf(JSONObject obj) {
        LinkedHashMap<String, JSONObject> out = new LinkedHashMap<>();
        for (java.util.Iterator<String> it = obj.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONObject v = obj.optJSONObject(k);
            if (v != null) out.put(k, v);
        }
        return out;
    }

    public synchronized int importJson(JSONObject payload) throws JSONException {
        JSONArray notes = payload.optJSONArray("notes");
        if (notes == null) return 0;
        int count = 0;
        for (int i = 0; i < notes.length(); i++) {
            JSONObject item = notes.optJSONObject(i);
            if (item == null) continue;
            String mac = item.optString("mac", "");
            if (mac.isEmpty()) continue;
            setNote(mac, item.optString("name", ""), item.optString("note", ""));
            count++;
        }
        return count;
    }
}
