package com.cjy.catphone;

import android.app.KeyguardManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * 定时锁定：**按时间节点锁，不做轮询**。
 *
 * 节点定义：每个时段内，从 start 起每隔 interval 秒一个锁屏时刻，直到 end（不含）：
 *   12:00-13:30 @300s → 12:00, 12:05, 12:10, … , 13:25
 * 所有时段的节点合起来取「下一个最近的点」，到点就锁（已经锁着/灭屏就跳过，等下一个节点）。
 *
 * 数据模型：prefs 的 `lock_windows` 是 JSON 数组，每条 {start, end, interval}：
 *   [{"start":720,"end":810,"interval":300}, {"start":1380,"end":420,"interval":180}]
 * start/end 是「一天内的分钟数」（0..1439），start > end 表示跨天
 * （23:00 → 07:00 存 1380/420），start == end 视为全天。
 *
 * 为什么不用「每 N 秒轮询一次」：轮询要自己决定节拍、还要防亮屏广播抢锁，
 * 一旦某个增强（比如亮屏立刻查）绕过间隔，「每 N 分钟一次」就变成摆设。
 * 算节点则是**一次性算出最近的那个时刻**，到点干活，语义和用户看到的完全一致。
 */
final class LockSched {

    static final String K_ENABLED = "lock_enabled";
    static final String K_WINDOWS = "lock_windows";      // JSON 数组（每条含 interval）
    static final String K_START = "lock_start_min";      // 老版单时段键，只用于迁移
    static final String K_END = "lock_end_min";
    static final String K_INTERVAL = "lock_interval_sec"; // 老版全局间隔，迁移时给每条时段当默认值
    static final String K_LAST_AT = "lock_last_at";
    static final String K_LAST_MSG = "lock_last_msg";

    /** 单个时段的间隔下限 5 秒 */
    static final int MIN_INTERVAL = 5;
    static final int MAX_INTERVAL = 86400;
    static final int DEFAULT_INTERVAL = 60;
    /** 没有可用节点时（未启用/没时段）多久重新看一次，等用户改设置会 kick 唤醒 */
    static final long IDLE_MS = 10 * 60_000L;

    /** 一个时段（分钟数 + 这段自己的检查间隔秒数） */
    static final class Win {
        int start;
        int end;
        int interval;

        Win(int start, int end, int interval) {
            this.start = start;
            this.end = end;
            this.interval = clampInterval(interval);
        }

        boolean crossDay() {
            return start > end;
        }

        boolean allDay() {
            return start == end;
        }

        String text() {
            return fmt(start) + " → " + fmt(end)
                    + (allDay() ? "（全天）" : (crossDay() ? "（跨天）" : ""))
                    + " · 每 " + fmtInterval(interval);
        }
    }

    private LockSched() {
    }

    private static SharedPreferences sp(Context c) {
        return Prefs.get(c);
    }

    static int clampInterval(int v) {
        return Math.max(MIN_INTERVAL, Math.min(MAX_INTERVAL, v));
    }

    static boolean enabled(Context c) {
        return sp(c).getBoolean(K_ENABLED, false);
    }

    /** 老版全局间隔，只用来给迁移过来的时段当默认值 */
    private static int legacyInterval(Context c) {
        return clampInterval(sp(c).getInt(K_INTERVAL, DEFAULT_INTERVAL));
    }

    /** 时段列表。老数据（单时段键 / 没有 interval 字段）迁移成带间隔的条目。 */
    static List<Win> windows(Context c) {
        List<Win> out = new ArrayList<>();
        String raw = sp(c).getString(K_WINDOWS, "");
        if (raw == null || raw.isEmpty()) {
            out.add(new Win(sp(c).getInt(K_START, 23 * 60), sp(c).getInt(K_END, 7 * 60),
                    legacyInterval(c)));
            return out;
        }
        try {
            JSONArray a = new JSONArray(raw);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                int s = o.optInt("start", -1);
                int e = o.optInt("end", -1);
                int iv = o.optInt("interval", 0);
                if (s >= 0 && s < 1440 && e >= 0 && e < 1440) {
                    out.add(new Win(s, e, iv > 0 ? iv : legacyInterval(c)));
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    static void save(Context c, boolean enabled, List<Win> ws) {
        JSONArray a = new JSONArray();
        for (Win w : ws) {
            try {
                a.put(new JSONObject()
                        .put("start", w.start)
                        .put("end", w.end)
                        .put("interval", clampInterval(w.interval)));
            } catch (Throwable ignored) {
            }
        }
        sp(c).edit()
                .putBoolean(K_ENABLED, enabled)
                .putString(K_WINDOWS, a.toString())
                .apply();
    }

    static ComponentName cn(Context c) {
        return LockAdmin.cn(c);
    }

    static boolean adminActive(Context c) {
        try {
            DevicePolicyManager d = (DevicePolicyManager)
                    c.getSystemService(Context.DEVICE_POLICY_SERVICE);
            return d != null && d.isAdminActive(cn(c));
        } catch (Throwable t) {
            return false;
        }
    }

    /** start == end 视为全天；start > end 是跨天；半开区间（结束不含） */
    static boolean inWindow(int start, int end, int nowMin) {
        if (start == end) return true;
        if (start < end) return nowMin >= start && nowMin < end;
        return nowMin >= start || nowMin < end;
    }

    static boolean inAnyWindow(List<Win> ws, int nowMin) {
        for (Win w : ws) if (inWindow(w.start, w.end, nowMin)) return true;
        return false;
    }

    /** 当前命中所有时段里最小的间隔 */
    static int minIntervalOfIntervals(List<Win> ws, int nowMin) {
        int best = Integer.MAX_VALUE;
        for (Win w : ws) {
            if (inWindow(w.start, w.end, nowMin)) best = Math.min(best, clampInterval(w.interval));
        }
        return best == Integer.MAX_VALUE ? DEFAULT_INTERVAL : best;
    }

    static int nowMin() {
        Calendar c = Calendar.getInstance();
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
    }

    /** 灭屏也算「已锁」：灭着屏没人在用，不需要主动锁 */
    static boolean locked(Context c) {
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) return true;
            KeyguardManager km = (KeyguardManager)
                    c.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable t) {
            return false;
        }
    }

    private static void note(Context c, String msg) {
        if (msg.equals(lastMsg(c))) return;
        sp(c).edit()
                .putLong(K_LAST_AT, System.currentTimeMillis())
                .putString(K_LAST_MSG, msg)
                .apply();
    }

    static long lastAt(Context c) {
        return sp(c).getLong(K_LAST_AT, 0);
    }

    static String lastMsg(Context c) {
        return sp(c).getString(K_LAST_MSG, "");
    }

    /** 间隔给人看的写法：整分钟写「5 分钟（300 秒）」，否则写「45 秒」 */
    static String fmtInterval(int sec) {
        if (sec >= 60 && sec % 60 == 0) return (sec / 60) + " 分钟（" + sec + " 秒）";
        return sec + " 秒";
    }

    /** 分钟数 → "23:05" */
    static String fmt(int min) {
        int m = ((min % 1440) + 1440) % 1440;
        return String.format(Locale.US, "%02d:%02d", m / 60, m % 60);
    }

    /** 毫秒时间戳 → "23:05:30" */
    static String fmtTime(long ms) {
        return new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date(ms));
    }

    /**
     * 下一个锁屏节点的绝对时间戳；没有可用节点返回 Long.MAX_VALUE。
     *
     * 每个时段在「昨天/今天/明天」三个基准日各算一次区间，这样跨天时段
     * （昨晚 23:00 开始的段延续到今天早上）也不会漏。
     */
    static long nextNodeAt(List<Win> ws, long nowMs) {
        if (ws.isEmpty()) return Long.MAX_VALUE;
        Calendar z = Calendar.getInstance();
        z.setTimeInMillis(nowMs);
        z.set(Calendar.HOUR_OF_DAY, 0);
        z.set(Calendar.MINUTE, 0);
        z.set(Calendar.SECOND, 0);
        z.set(Calendar.MILLISECOND, 0);
        long day0 = z.getTimeInMillis();

        long best = Long.MAX_VALUE;
        for (int d = -1; d <= 1; d++) {
            long base = day0 + (long) d * 86400_000L;
            for (Win w : ws) {
                long s = base + w.start * 60_000L;
                long e = base + w.end * 60_000L;
                if (e <= s) e += 86400_000L;        // 跨天 / 全天
                if (nowMs >= e) continue;           // 这个区间整体已经过去
                long ivMs = Math.max(MIN_INTERVAL, w.interval) * 1000L;
                long node;
                if (nowMs <= s) {
                    node = s;                       // 还没开始，第一个节点就是开始时刻
                } else {
                    node = s + ((nowMs - s + ivMs - 1) / ivMs) * ivMs;   // 向上取整到节点
                }
                if (node <= nowMs) node += ivMs;    // 正好踩在节点上 → 取下一个
                if (node >= e) continue;            // 这个区间的节点用完了
                if (node < best) best = node;
            }
        }
        return best;
    }

    /** 距离下一个节点还有多少毫秒（没有节点就 IDLE_MS） */
    static long msToNextNode(Context c) {
        if (!enabled(c)) return IDLE_MS;
        List<Win> ws = windows(c);
        if (ws.isEmpty()) return IDLE_MS;
        long now = System.currentTimeMillis();
        long at = nextNodeAt(ws, now);
        if (at == Long.MAX_VALUE) return IDLE_MS;
        return Math.max(1000L, at - now);
    }

    /**
     * 到点执行：没锁就锁。已锁/灭屏什么都不做，等下一个节点。
     *
     * 一律返回一句结果文案（跳过也返回原因）——「沉默跳过」让排障只能靠反推，
     * 所以每个分支都要留下一行日志。
     */
    static String fireDue(Context c) {
        if (!enabled(c)) {
            note(c, "定时锁未启用");
            return "跳过：未启用";
        }
        List<Win> ws = windows(c);
        if (ws.isEmpty()) {
            note(c, "没有设置时段");
            return "跳过：没时段";
        }
        if (!inAnyWindow(ws, nowMin())) {
            note(c, "不在时段");
            return "跳过：不在时段";
        }
        return lockOnce(c);
    }

    /** 手动「立即检查一次」：不看节点，马上判一次 */
    static String tryLock(Context c) {
        if (!enabled(c)) {
            note(c, "定时锁未启用");
            return null;
        }
        List<Win> ws = windows(c);
        if (ws.isEmpty()) {
            note(c, "没有设置时段");
            return null;
        }
        if (!inAnyWindow(ws, nowMin())) {
            note(c, "不在时段");
            return null;
        }
        return lockOnce(c);
    }

    /** 真锁一次；每个分支都返回文案（跳过也返回原因） */
    static String lockOnce(Context c) {
        if (!adminActive(c)) {
            String m = "设备管理器未授权，锁不了";
            note(c, m);
            return m;
        }
        if (locked(c)) {
            note(c, "已锁定（不必再锁）");
            return "跳过：屏幕灭或已锁";
        }
        try {
            DevicePolicyManager d = (DevicePolicyManager)
                    c.getSystemService(Context.DEVICE_POLICY_SERVICE);
            d.lockNow();
            String m = "已锁屏 " + fmtTime(System.currentTimeMillis());
            note(c, m);
            return m;
        } catch (Throwable t) {
            String m = "锁屏失败：" + t;
            note(c, m);
            return m;
        }
    }

    /**
     * 最近一个「已经到过」的节点（正好踩上也算）；还没有任何窗口经历过节点就返回 Long.MIN_VALUE。
     *
     * 用途：心跳里做漏节点自愈——定时器按 uptime 走，设备深度休眠时那个钟停走，
     * 一次性 postDelayed 的到点会被整体推后（实测能推后十几分钟）。所以每 15 秒
     * 顺手比一次「现在是不是已经越过了一个还没处理的节点」，越过了就立刻补锁。
     */
    static long lastNodeAt(List<Win> ws, long nowMs) {
        if (ws.isEmpty()) return Long.MIN_VALUE;
        Calendar z = Calendar.getInstance();
        z.setTimeInMillis(nowMs);
        z.set(Calendar.HOUR_OF_DAY, 0);
        z.set(Calendar.MINUTE, 0);
        z.set(Calendar.SECOND, 0);
        z.set(Calendar.MILLISECOND, 0);
        long day0 = z.getTimeInMillis();

        long best = Long.MIN_VALUE;
        for (int d = -1; d <= 1; d++) {
            long base = day0 + (long) d * 86400_000L;
            for (Win w : ws) {
                long s = base + w.start * 60_000L;
                long e = base + w.end * 60_000L;
                if (e <= s) e += 86400_000L;
                if (nowMs < s) continue;            // 这个区间还没开始
                long ivMs = Math.max(MIN_INTERVAL, w.interval) * 1000L;
                long upto = Math.min(nowMs, e - 1);  // 结束不含，所以最多算到 e-1ms
                long node = s + ((upto - s) / ivMs) * ivMs;   // 向下取整 = 最后一个已到节点
                if (node >= s && node < e && node > best) best = node;
            }
        }
        return best;
    }

    /** 给界面用的一句话状态 */
    static String statusLine(Context c) {
        if (!enabled(c)) return "未启用";
        List<Win> ws = windows(c);
        if (ws.isEmpty()) return "已启用 · 但没设时段";
        long at = nextNodeAt(ws, System.currentTimeMillis());
        return (inAnyWindow(ws, nowMin()) ? "运行中 · 时段内" : "待机 · 时段外")
                + " · " + ws.size() + " 个时段 · 下次 "
                + (at == Long.MAX_VALUE ? "无节点" : fmtTime(at));
    }
}
