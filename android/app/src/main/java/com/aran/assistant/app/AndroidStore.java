package com.aran.assistant.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import com.aran.assistant.core.Store;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** SQLite persistence for the Android app. */
public class AndroidStore extends SQLiteOpenHelper implements Store {
    private static final String DB_NAME = "aran.db";
    private static final int DB_VERSION = 1;

    public AndroidStore(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS memory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, fact TEXT UNIQUE NOT NULL, ts REAL NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS reminders ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, due REAL NOT NULL, text TEXT NOT NULL, "
                + "done INTEGER NOT NULL DEFAULT 0, notified INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE IF NOT EXISTS actions ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, ts REAL NOT NULL, channel TEXT NOT NULL, "
                + "tool TEXT NOT NULL, args TEXT NOT NULL, result TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS approvals ("
                + "id TEXT PRIMARY KEY, conversation_id TEXT NOT NULL, created REAL NOT NULL, "
                + "action TEXT NOT NULL, args TEXT NOT NULL, description TEXT NOT NULL, "
                + "status TEXT NOT NULL DEFAULT 'pending')");
        db.execSQL("CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) { }

    private static double now() { return System.currentTimeMillis() / 1000.0; }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    // ------------------------------------------------------------------ memory
    @Override public synchronized boolean addMemory(String fact, int limit) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("fact", fact);
        cv.put("ts", now());
        long id = db.insertWithOnConflict("memory", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
        if (id == -1) return false;
        db.execSQL("DELETE FROM memory WHERE id <= (SELECT MAX(id) - ? FROM memory)", new Object[]{Math.max(1, limit)});
        return true;
    }

    @Override public synchronized List<MemFact> listMemory(int limit) {
        List<MemFact> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT id, fact, ts FROM memory ORDER BY id ASC LIMIT ?", new String[]{String.valueOf(Math.max(1, limit))});
        try {
            while (c.moveToNext()) {
                MemFact m = new MemFact();
                m.id = c.getLong(0);
                m.fact = c.getString(1);
                m.ts = c.getDouble(2);
                out.add(m);
            }
        } finally { c.close(); }
        return out;
    }

    @Override public synchronized List<String> memoryFacts(int limit) {
        List<String> out = new ArrayList<>();
        for (MemFact m : listMemory(limit)) out.add(m.fact);
        return out;
    }

    @Override public synchronized int forgetMemory(String words) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        // SQLite LIKE is case-insensitive for ASCII by default.
        return db.delete("memory", "fact LIKE ?", new String[]{"%" + (words == null ? "" : words) + "%"});
    }

    @Override public synchronized boolean deleteMemoryId(long id) {
        return getWritableDatabase().delete("memory", "id = ?", new String[]{String.valueOf(id)}) > 0;
    }

    // ------------------------------------------------------------------ reminders
    @Override public synchronized long addReminder(double due, String text) {
        ContentValues cv = new ContentValues();
        cv.put("due", due);
        cv.put("text", text);
        return getWritableDatabase().insertOrThrow("reminders", null, cv);
    }

    @Override public synchronized List<Reminder> listReminders(boolean includeDone) {
        List<Reminder> out = new ArrayList<>();
        String q = "SELECT id, due, text, done, notified FROM reminders"
                + (includeDone ? "" : " WHERE done = 0") + " ORDER BY due ASC LIMIT 200";
        Cursor c = getReadableDatabase().rawQuery(q, null);
        try {
            while (c.moveToNext()) {
                Reminder r = new Reminder();
                r.id = c.getLong(0);
                r.due = c.getDouble(1);
                r.text = c.getString(2);
                r.done = c.getInt(3) != 0;
                r.notified = c.getInt(4) != 0;
                out.add(r);
            }
        } finally { c.close(); }
        return out;
    }

    @Override public synchronized int cancelReminder(String key) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("done", 1);
        if (key != null && key.matches("\\d+")) {
            return db.update("reminders", cv, "done = 0 AND id = ?", new String[]{key});
        }
        return db.update("reminders", cv, "done = 0 AND text LIKE ?", new String[]{"%" + (key == null ? "" : key) + "%"});
    }

    @Override public synchronized List<Reminder> dueReminders(double now) {
        SQLiteDatabase db = getWritableDatabase();
        List<Reminder> out = new ArrayList<>();
        db.beginTransaction();
        try {
            Cursor c = db.rawQuery(
                    "SELECT id, due, text FROM reminders WHERE done = 0 AND notified = 0 AND due <= ? ORDER BY due ASC",
                    new String[]{String.valueOf(now)});
            try {
                while (c.moveToNext()) {
                    Reminder r = new Reminder();
                    r.id = c.getLong(0);
                    r.due = c.getDouble(1);
                    r.text = c.getString(2);
                    out.add(r);
                }
            } finally { c.close(); }
            if (!out.isEmpty()) {
                StringBuilder ids = new StringBuilder();
                String[] args = new String[out.size()];
                for (int i = 0; i < out.size(); i++) {
                    if (i > 0) ids.append(",");
                    ids.append("?");
                    args[i] = String.valueOf(out.get(i).id);
                }
                ContentValues cv = new ContentValues();
                cv.put("notified", 1);
                cv.put("done", 1);
                db.update("reminders", cv, "id IN (" + ids + ")", args);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        return out;
    }

    // ------------------------------------------------------------------ actions
    @Override public synchronized void logAction(String channel, String tool, String args, String result) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("ts", now());
        cv.put("channel", cut(channel, 120));
        cv.put("tool", cut(tool, 80));
        cv.put("args", cut(args, 500));
        cv.put("result", cut(result, 500));
        db.insertOrThrow("actions", null, cv);
        db.execSQL("DELETE FROM actions WHERE id <= (SELECT MAX(id) - ? FROM actions)", new Object[]{5000});
    }

    @Override public synchronized List<Action> recentActions(int limit) {
        limit = Math.max(1, Math.min(limit, 500));
        List<Action> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT id, ts, channel, tool, args, result FROM actions ORDER BY id DESC LIMIT ?",
                new String[]{String.valueOf(limit)});
        try {
            while (c.moveToNext()) {
                Action a = new Action();
                a.id = c.getLong(0);
                a.ts = c.getDouble(1);
                a.channel = c.getString(2);
                a.tool = c.getString(3);
                a.args = c.getString(4);
                a.result = c.getString(5);
                out.add(a);
            }
        } finally { c.close(); }
        return out;
    }

    // ------------------------------------------------------------------ approvals
    @Override public synchronized Approval createApproval(String id, String conversationId, String action,
                                                          JSONObject args, String description) {
        ContentValues cv = new ContentValues();
        cv.put("id", id);
        cv.put("conversation_id", conversationId);
        cv.put("created", now());
        cv.put("action", action);
        cv.put("args", args == null ? "{}" : args.toString());
        cv.put("description", description);
        cv.put("status", "pending");
        getWritableDatabase().insertOrThrow("approvals", null, cv);
        return getApproval(id);
    }

    private static Approval readApproval(Cursor c) {
        Approval a = new Approval();
        a.id = c.getString(c.getColumnIndexOrThrow("id"));
        a.conversationId = c.getString(c.getColumnIndexOrThrow("conversation_id"));
        a.created = (long) c.getDouble(c.getColumnIndexOrThrow("created"));
        a.action = c.getString(c.getColumnIndexOrThrow("action"));
        String rawArgs = c.getString(c.getColumnIndexOrThrow("args"));
        JSONObject parsed;
        try { parsed = new JSONObject(rawArgs == null ? "{}" : rawArgs); }
        catch (Exception e) { parsed = new JSONObject(); }
        a.args = parsed;
        a.description = c.getString(c.getColumnIndexOrThrow("description"));
        a.status = c.getString(c.getColumnIndexOrThrow("status"));
        return a;
    }

    @Override public synchronized Approval getApproval(String id) {
        Cursor c = getReadableDatabase().rawQuery("SELECT * FROM approvals WHERE id = ?", new String[]{id});
        try {
            return c.moveToFirst() ? readApproval(c) : null;
        } finally { c.close(); }
    }

    @Override public synchronized Approval pendingApproval(String conversationId) {
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT * FROM approvals WHERE conversation_id = ? AND status = 'pending' ORDER BY created DESC LIMIT 1",
                new String[]{conversationId});
        try {
            return c.moveToFirst() ? readApproval(c) : null;
        } finally { c.close(); }
    }

    @Override public synchronized List<Approval> listPendingApprovals() {
        List<Approval> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT * FROM approvals WHERE status = 'pending' ORDER BY created ASC", null);
        try {
            while (c.moveToNext()) out.add(readApproval(c));
        } finally { c.close(); }
        return out;
    }

    @Override public synchronized boolean resolveApproval(String id, String status) {
        Set<String> valid = new HashSet<>();
        valid.add("approved"); valid.add("denied"); valid.add("discarded");
        if (!valid.contains(status)) throw new IllegalArgumentException("invalid approval status");
        ContentValues cv = new ContentValues();
        cv.put("status", status);
        return getWritableDatabase().update("approvals", cv, "id = ? AND status = 'pending'",
                new String[]{id}) > 0;
    }

    @Override public synchronized int countPending() {
        Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM approvals WHERE status = 'pending'", null);
        try {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } finally { c.close(); }
    }

    // ------------------------------------------------------------------ kv
    @Override public synchronized String kvGet(String key) {
        Cursor c = getReadableDatabase().rawQuery("SELECT v FROM kv WHERE k = ?", new String[]{key});
        try {
            return c.moveToFirst() ? c.getString(0) : null;
        } finally { c.close(); }
    }

    @Override public synchronized void kvPut(String key, String value) {
        ContentValues cv = new ContentValues();
        cv.put("k", key);
        cv.put("v", value);
        getWritableDatabase().insertWithOnConflict("kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }
}
