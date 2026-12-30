package com.aran.assistant.core;

import org.json.JSONObject;

import java.util.List;

/** Persistence contract (SQLite on Android, in-memory for JVM tests). */
public interface Store {
    class MemFact { public long id; public String fact; public double ts; }
    class Reminder { public long id; public double due; public String text; public boolean done; public boolean notified; }
    class Action { public long id; public double ts; public String channel; public String tool; public String args; public String result; }
    class Approval {
        public String id; public String conversationId; public long created; public String action;
        public JSONObject args; public String description; public String status;
    }

    boolean addMemory(String fact, int limit);
    List<MemFact> listMemory(int limit);
    List<String> memoryFacts(int limit);
    int forgetMemory(String words);
    boolean deleteMemoryId(long id);

    long addReminder(double due, String text);
    List<Reminder> listReminders(boolean includeDone);
    int cancelReminder(String key);
    List<Reminder> dueReminders(double now);

    void logAction(String channel, String tool, String args, String result);
    List<Action> recentActions(int limit);

    Approval createApproval(String id, String conversationId, String action, JSONObject args, String description);
    Approval getApproval(String id);
    Approval pendingApproval(String conversationId);
    List<Approval> listPendingApprovals();
    boolean resolveApproval(String id, String status);
    int countPending();

    String kvGet(String key);
    void kvPut(String key, String value);
}
