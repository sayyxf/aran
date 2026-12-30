package com.aran.assistant.core;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** In-memory Store used by JVM tests; Android uses SQLite. */
public class MemStore implements Store {
    private long nextMemory = 1, nextReminder = 1, nextAction = 1;
    private final List<MemFact> memories = new ArrayList<>();
    private final List<Reminder> reminders = new ArrayList<>();
    private final List<Action> actions = new ArrayList<>();
    private final Map<String, Approval> approvals = new LinkedHashMap<>();
    private final Map<String, String> kv = new LinkedHashMap<>();

    private static double now() { return System.currentTimeMillis() / 1000.0; }

    @Override public synchronized boolean addMemory(String fact, int limit) {
        for (MemFact m : memories) if (m.fact.equals(fact)) return false;
        MemFact m = new MemFact();
        m.id = nextMemory++; m.fact = fact; m.ts = now();
        memories.add(m);
        while (memories.size() > Math.max(1, limit)) memories.remove(0);
        return true;
    }

    @Override public synchronized List<MemFact> listMemory(int limit) {
        List<MemFact> out = new ArrayList<>();
        for (int i = 0; i < memories.size() && i < limit; i++) out.add(memories.get(i));
        return out;
    }

    @Override public synchronized List<String> memoryFacts(int limit) {
        List<String> out = new ArrayList<>();
        for (MemFact m : listMemory(limit)) out.add(m.fact);
        return out;
    }

    @Override public synchronized int forgetMemory(String words) {
        String needle = words == null ? "" : words.toLowerCase(Locale.ROOT);
        int removed = 0;
        for (int i = memories.size() - 1; i >= 0; i--) {
            if (memories.get(i).fact.toLowerCase(Locale.ROOT).contains(needle)) {
                memories.remove(i); removed++;
            }
        }
        return removed;
    }

    @Override public synchronized boolean deleteMemoryId(long id) {
        for (int i = 0; i < memories.size(); i++) {
            if (memories.get(i).id == id) { memories.remove(i); return true; }
        }
        return false;
    }

    @Override public synchronized long addReminder(double due, String text) {
        Reminder r = new Reminder();
        r.id = nextReminder++; r.due = due; r.text = text;
        reminders.add(r);
        return r.id;
    }

    @Override public synchronized List<Reminder> listReminders(boolean includeDone) {
        List<Reminder> out = new ArrayList<>();
        for (Reminder r : reminders) if (includeDone || !r.done) out.add(copy(r));
        out.sort(Comparator.comparingDouble(r -> r.due));
        return out;
    }

    private static Reminder copy(Reminder r) {
        Reminder c = new Reminder();
        c.id = r.id; c.due = r.due; c.text = r.text; c.done = r.done; c.notified = r.notified;
        return c;
    }

    @Override public synchronized int cancelReminder(String key) {
        int changed = 0;
        boolean numeric = key != null && key.matches("\\d+");
        for (Reminder r : reminders) {
            if (r.done) continue;
            boolean match = numeric ? String.valueOf(r.id).equals(key)
                    : r.text.toLowerCase(Locale.ROOT).contains(key == null ? "" : key.toLowerCase(Locale.ROOT));
            if (match) { r.done = true; changed++; }
        }
        return changed;
    }

    @Override public synchronized List<Reminder> dueReminders(double now) {
        List<Reminder> out = new ArrayList<>();
        for (Reminder r : reminders) {
            if (!r.done && !r.notified && r.due <= now) {
                r.notified = true; r.done = true;
                Reminder c = copy(r); c.done = false; c.notified = false;
                out.add(c);
            }
        }
        out.sort(Comparator.comparingDouble(r -> r.due));
        return out;
    }

    @Override public synchronized void logAction(String channel, String tool, String args, String result) {
        Action a = new Action();
        a.id = nextAction++; a.ts = now();
        a.channel = cut(channel, 120); a.tool = cut(tool, 80); a.args = cut(args, 500); a.result = cut(result, 500);
        actions.add(a);
        while (actions.size() > 5000) actions.remove(0);
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    @Override public synchronized List<Action> recentActions(int limit) {
        limit = Math.max(1, Math.min(limit, 500));
        List<Action> out = new ArrayList<>();
        for (int i = actions.size() - 1; i >= 0 && out.size() < limit; i--) out.add(actions.get(i));
        return out;
    }

    @Override public synchronized Approval createApproval(String id, String conversationId, String action, JSONObject args, String description) {
        Approval a = new Approval();
        a.id = id; a.conversationId = conversationId; a.created = (long) now();
        a.action = action; a.args = copyJson(args); a.description = description; a.status = "pending";
        approvals.put(id, a);
        return copyApproval(a);
    }

    private static JSONObject copyJson(JSONObject obj) {
        try { return obj == null ? new JSONObject() : new JSONObject(obj.toString()); }
        catch (Exception e) { return new JSONObject(); }
    }

    private static Approval copyApproval(Approval a) {
        if (a == null) return null;
        Approval c = new Approval();
        c.id = a.id; c.conversationId = a.conversationId; c.created = a.created; c.action = a.action;
        c.args = copyJson(a.args); c.description = a.description; c.status = a.status;
        return c;
    }

    @Override public synchronized Approval getApproval(String id) {
        return copyApproval(approvals.get(id));
    }

    @Override public synchronized Approval pendingApproval(String conversationId) {
        Approval best = null;
        for (Approval a : approvals.values()) {
            if ("pending".equals(a.status) && a.conversationId.equals(conversationId)) {
                if (best == null || a.created >= best.created) best = a;
            }
        }
        return copyApproval(best);
    }

    @Override public synchronized List<Approval> listPendingApprovals() {
        List<Approval> out = new ArrayList<>();
        for (Approval a : approvals.values()) if ("pending".equals(a.status)) out.add(copyApproval(a));
        out.sort(Comparator.comparingLong(a -> a.created));
        return out;
    }

    @Override public synchronized boolean resolveApproval(String id, String status) {
        Set<String> ok = new HashSet<>(Arrays.asList("approved", "denied", "discarded"));
        if (!ok.contains(status)) throw new IllegalArgumentException("invalid approval status");
        Approval a = approvals.get(id);
        if (a == null || !"pending".equals(a.status)) return false;
        a.status = status;
        return true;
    }

    @Override public synchronized int countPending() {
        int n = 0;
        for (Approval a : approvals.values()) if ("pending".equals(a.status)) n++;
        return n;
    }

    @Override public synchronized String kvGet(String key) { return kv.get(key); }

    @Override public synchronized void kvPut(String key, String value) { kv.put(key, value); }
}
