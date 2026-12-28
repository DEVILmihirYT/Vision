package com.devilmihir.vision;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Persistent delayed-task scheduler for a Vision session.
 *
 * Lets the user give long or waiting tasks such as "10 seconds baad photo
 * kheencho" or "2 ghante baad ..." and keeps them alive for up to 24 hours
 * while the session's foreground service + wake lock are running.
 *
 * Tasks store only the command text and due time. One-time secrets (OTP,
 * password, PIN) are never accepted into the schedule by CommandProcessor.
 */
public final class TaskScheduler {
    public static final long MAX_DELAY_MS = 24L * 60L * 60L * 1000L;
    private static final String FILE = "vision_scheduled_tasks";
    private static final String KEY = "tasks";
    private static final int MAX_TASKS = 32;

    public interface Listener {
        void onTaskDue(String command);
    }

    public static final class Task {
        public final long id;
        public final long dueAt;
        public final String command;

        Task(long id, long dueAt, String command) {
            this.id = id;
            this.dueAt = dueAt;
            this.command = command;
        }
    }

    private final SharedPreferences sp;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<Task> tasks = new ArrayList<>();
    private Listener listener;
    private long nextId = 1L;
    private final Runnable fire = this::fireDue;

    public TaskScheduler(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
        load();
    }

    private synchronized void load() {
        tasks.clear();
        try {
            String raw = sp.getString(KEY, "[]");
            JSONArray arr = new JSONArray(raw == null ? "[]" : raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String cmd = o.optString("cmd", "");
                if (cmd.trim().isEmpty()) continue;
                long id = o.optLong("id", nextId);
                long due = o.optLong("due", 0L);
                tasks.add(new Task(id, due, cmd));
                if (id >= nextId) nextId = id + 1;
            }
        } catch (Throwable ignored) {
            tasks.clear();
        }
    }

    private synchronized void persist() {
        try {
            JSONArray arr = new JSONArray();
            for (Task t : tasks) {
                JSONObject o = new JSONObject();
                o.put("id", t.id);
                o.put("due", t.dueAt);
                o.put("cmd", t.command);
                arr.put(o);
            }
            sp.edit().putString(KEY, arr.toString()).apply();
        } catch (Throwable ignored) {}
    }

    public void start(Listener l) {
        synchronized (this) {
            listener = l;
            load();
            long now = System.currentTimeMillis();
            // Drop long-overdue tasks from an old/dead session; keep recently due ones.
            Iterator<Task> it = tasks.iterator();
            boolean changed = false;
            while (it.hasNext()) {
                Task t = it.next();
                if (t.dueAt < now - 60000L) {
                    it.remove();
                    changed = true;
                }
            }
            if (changed) persist();
        }
        handler.removeCallbacks(fire);
        scheduleNext();
    }

    public void stop(boolean clearTasks) {
        handler.removeCallbacks(fire);
        synchronized (this) {
            listener = null;
            if (clearTasks) {
                tasks.clear();
                persist();
            }
        }
    }

    /** Schedules a command after delayMs. Returns the absolute due time, or -1 if rejected. */
    public long schedule(String command, long delayMs) {
        if (command == null) return -1L;
        String cmd = command.trim();
        if (cmd.isEmpty()) return -1L;
        if (delayMs < 500L) delayMs = 500L;
        if (delayMs > MAX_DELAY_MS) return -1L;
        long dueAt;
        synchronized (this) {
            if (tasks.size() >= MAX_TASKS) return -1L;
            dueAt = System.currentTimeMillis() + delayMs;
            tasks.add(new Task(nextId++, dueAt, cmd));
            persist();
        }
        handler.post(this::scheduleNext);
        return dueAt;
    }

    public synchronized int count() {
        return tasks.size();
    }

    public synchronized long nextDueAt() {
        long min = 0L;
        for (Task t : tasks) {
            if (min == 0L || t.dueAt < min) min = t.dueAt;
        }
        return min;
    }

    public synchronized List<Task> snapshot() {
        return new ArrayList<>(tasks);
    }

    public void cancelAll() {
        handler.removeCallbacks(fire);
        synchronized (this) {
            tasks.clear();
            persist();
        }
    }

    private void scheduleNext() {
        long next;
        synchronized (this) {
            next = 0L;
            for (Task t : tasks) {
                if (next == 0L || t.dueAt < next) next = t.dueAt;
            }
        }
        handler.removeCallbacks(fire);
        if (next == 0L) return;
        long delay = next - System.currentTimeMillis();
        if (delay < 0L) delay = 0L;
        // Cap each wait so wall-clock changes are picked up.
        if (delay > 60000L) delay = 60000L;
        handler.postDelayed(fire, delay);
    }

    private void fireDue() {
        long now = System.currentTimeMillis();
        List<String> due = new ArrayList<>();
        synchronized (this) {
            Iterator<Task> it = tasks.iterator();
            while (it.hasNext()) {
                Task t = it.next();
                if (t.dueAt <= now + 200L) {
                    due.add(t.command);
                    it.remove();
                }
            }
            if (!due.isEmpty()) persist();
        }
        Listener l;
        synchronized (this) {
            l = listener;
        }
        if (l != null) {
            for (String cmd : due) {
                try { l.onTaskDue(cmd); } catch (Throwable ignored) {}
            }
        }
        scheduleNext();
    }

    /** Reads tasks for dashboard display without owning a scheduler instance. */
    public static List<Task> peek(Context ctx) {
        TaskScheduler s = new TaskScheduler(ctx);
        return s.snapshot();
    }

    public static String describeForUi(Context ctx) {
        List<Task> list = peek(ctx);
        if (list.isEmpty()) return "";
        long next = 0L;
        for (Task t : list) {
            if (next == 0L || t.dueAt < next) next = t.dueAt;
        }
        long secs = Math.max(0L, (next - System.currentTimeMillis()) / 1000L);
        return list.size() + " scheduled • next in " + formatDuration(secs)
                + " • " + list.get(0).command;
    }

    public static String formatDuration(long seconds) {
        if (seconds < 60) return seconds + "s";
        long mins = seconds / 60;
        if (mins < 60) return mins + "m " + (seconds % 60) + "s";
        long hrs = mins / 60;
        return String.format(Locale.US, "%dh %02dm", hrs, mins % 60);
    }
}
