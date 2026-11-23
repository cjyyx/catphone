package com.cjy.catphone;

import android.app.Notification;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 通知采集：需要用户在「通知使用权」里勾上 catphone。
 *
 * v2：抓全部能拿到的字段 —— 标题/正文/长文本/多行/会话（MessagingStyle）、
 * 通知按钮、颜色、进度、声音震动、小图标与大图标的压缩位图，以及**整条
 * Notification 的原始 parcel**（点击跳转要靠它反序列化出 PendingIntent）。
 *
 * 写库一律丢到单线程 executor：onNotificationPosted 跑在系统的 binder 线程上，
 * 在那里做磁盘 IO 会拖慢通知回调甚至把 binder 线程占住。
 */
public class NotiListener extends NotificationListenerService {

    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor();

    /** 单个文本字段的上限（够长，基本等于全文） */
    private static final int STR_MAX = 20000;

    /** 供 App 界面和 CLI 查询「采了多少条」用 */
    static volatile long lastPostAt = 0;

    /** 排障用：监听器自己的日志写到 files/noti.log（不写 logcat，厂商 ROM 会卡） */
    static void dlog(android.content.Context ctx, String s) {
        if (ctx == null) return;
        final String line = System.currentTimeMillis() + " " + s + "\n";
        WRITER.execute(() -> {
            try {
                FileOutputStream o = new FileOutputStream(new File(ctx.getFilesDir(), "noti.log"), true);
                o.write(line.getBytes("UTF-8"));
                o.close();
            } catch (Throwable ignored) {
            }
        });
    }

    static volatile boolean CONNECTED = false;
    static volatile long LAST_POST = 0;
    static volatile long TOTAL_POST = 0;

    /**
     * 最近若干条通知的 contentIntent 本体（key -> PendingIntent）。
     *
     * 为什么放内存而不是落库：PendingIntent 的 parcel 里带 Binder 引用（IIntentSender），
     * Parcel.marshall() 遇到 Binder 会直接失败，所以没法持久化。进程活着就攥着，
     * 这样点按能精确跳回原页面；进程重启后退回「启动该 App」。
     */
    private static final java.util.LinkedHashMap<String, android.app.PendingIntent> PIS =
            new java.util.LinkedHashMap<String, android.app.PendingIntent>(320, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, android.app.PendingIntent> e) {
                    return size() > 300;
                }
            };

    static synchronized void rememberPi(String key, android.app.PendingIntent pi) {
        if (key == null || key.isEmpty() || pi == null) return;
        PIS.put(key, pi);
    }

    static synchronized android.app.PendingIntent pendingFor(String key) {
        if (key == null) return null;
        return PIS.get(key);
    }

    @Override
    public void onListenerConnected() {
        CONNECTED = true;
        dlog(getApplicationContext(), "listener 已连接");
        // 连上时把当前还在通知栏里的捞一遍，避免漏掉 App 启动之前就挂着的通知
        try {
            StatusBarNotification[] act = getActiveNotifications();
            if (act != null) {
                for (StatusBarNotification sbn : act) enqueue(sbn);
            }
        } catch (Throwable ignored) {
        }
        // 顺手把常驻连接服务带起来。
        // 依据：这个监听器是**系统托管**的，用户从最近任务划掉 App 之后，
        // 只要有新通知到达，系统就会重新 bind 它、把进程拉活 ——
        // 这是唯一不靠轮询/电池白名单的「自愈」时机，把握住就能让连接自己回来。
        // 后台启动前台服务可能被 Android 12+ 的 BAL 拦（BackgroundServiceStartNotAllowedException），
        // 拦了就静默失败，不影响通知记录本身。
        try {
            android.content.Intent i = new android.content.Intent(this, AgentService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
            dlog(getApplicationContext(), "监听器被系统拉起 → 顺带启动连接服务");
        } catch (Throwable t) {
            dlog(getApplicationContext(), "顺带启动连接服务失败：" + t);
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        // 不再逐条写日志：DB 已经全记了，这里每写一行只是一次多余的磁盘 IO
        enqueue(sbn);
    }

    @Override
    public void onListenerDisconnected() {
        CONNECTED = false;
        dlog(getApplicationContext(), "listener 断开");
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        // 历史保留，不删
    }

    private void enqueue(final StatusBarNotification sbn) {
        if (sbn == null) return;
        // 自己发的通知不记（否则前台服务通知会自我循环）
        if (getPackageName().equals(sbn.getPackageName())) return;
        lastPostAt = System.currentTimeMillis();
        LAST_POST = lastPostAt;
        TOTAL_POST++;
        final Context app = getApplicationContext();
        WRITER.execute(() -> {
            try {
                JSONObject o = toJson(sbn, app);
                // 用户在设置页维护的过滤规则：应用 + 正则 + 文本长度，命中就不入库
                if (Filters.drop(app, o.optString("pkg"), o.optString("app"),
                        o.optString("title"), o.optString("text"))) {
                    return;
                }
                NotifyDb.get(app).insert(app, o);
            } catch (Throwable ignored) {
            }
        });
    }

    // ------------------------------------------------------------ 字段抽取

    static JSONObject toJson(StatusBarNotification sbn, Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        String pkg = sbn.getPackageName();
        o.put("pkg", pkg);
        o.put("nid", sbn.getId());
        o.put("tag", sbn.getTag() == null ? "" : sbn.getTag());
        o.put("key", sbn.getKey());
        o.put("time", sbn.getPostTime());
        o.put("ongoing", sbn.isOngoing());
        o.put("clearable", sbn.isClearable());
        if (ctx != null) o.put("app", NotifyDb.label(ctx, pkg));

        Notification n = sbn.getNotification();
        if (n == null) return o;

        o.put("when", n.when);
        o.put("channel", n.getChannelId() == null ? "" : n.getChannelId());
        o.put("group", n.getGroup() == null ? "" : n.getGroup());
        o.put("sort", n.getSortKey() == null ? "" : n.getSortKey());
        o.put("category", n.category == null ? "" : n.category);
        o.put("ticker", str(n.tickerText));
        o.put("number", n.number);
        o.put("color", n.color);
        o.put("flags", n.flags);
        o.put("defaults", n.defaults);
        o.put("priority", n.priority);
        o.put("visibility", n.visibility);

        if (n.sound != null) o.put("sound", n.sound.toString());
        if (n.vibrate != null) {
            StringBuilder sb = new StringBuilder();
            for (long v : n.vibrate) {
                if (sb.length() > 0) sb.append(',');
                sb.append(v);
            }
            o.put("vibrate", sb.toString());
        }

        // 通知上的按钮（只有标题，动作本身拿不到）
        if (n.actions != null && n.actions.length > 0) {
            JSONArray acts = new JSONArray();
            for (Notification.Action a : n.actions) {
                JSONObject ao = new JSONObject();
                ao.put("title", str(a.title));
                ao.put("has_input", a.getRemoteInputs() != null && a.getRemoteInputs().length > 0);
                acts.put(ao);
            }
            o.put("actions", acts.toString());
        }

        Bundle ex = n.extras;
        String title = "", text = "";
        if (ex != null) {
            title = str(ex.getCharSequence(Notification.EXTRA_TITLE));
            text = str(ex.getCharSequence(Notification.EXTRA_TEXT));
            o.put("title", title);
            o.put("text", text);
            // bigText 单独存：很多 App 的正文和长文本不一样
            o.put("big", str(ex.getCharSequence(Notification.EXTRA_BIG_TEXT)));
            o.put("sub", str(ex.getCharSequence(Notification.EXTRA_SUB_TEXT)));
            o.put("info", str(ex.getCharSequence(Notification.EXTRA_INFO_TEXT)));
            o.put("summary", str(ex.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)));

            CharSequence[] lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if (lines != null) {
                StringBuilder sb = new StringBuilder();
                for (CharSequence cs : lines) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(str(cs));
                }
                o.put("text_lines", sb.toString());
            }
            o.put("messages", messages(ex));
            if (ex.containsKey(Notification.EXTRA_PROGRESS)) {
                o.put("progress", ex.getInt(Notification.EXTRA_PROGRESS, -1));
                o.put("progress_max", ex.getInt(Notification.EXTRA_PROGRESS_MAX, -1));
            }
            o.put("extras_json", dumpExtras(ex));
        }

        try {
            // 只把 PendingIntent 本体留在内存里（点按精确跳转靠它）；
            // intent_pkg 不存 —— 去掉兜底后没人读
            if (n.contentIntent != null) rememberPi(sbn.getKey(), n.contentIntent);
        } catch (Throwable ignored) {
        }

        // 图标：压缩后直接进库（小图标 96px，大图标 256px）
        Icon sm = null, lg = null;
        try {
            sm = n.getSmallIcon();
        } catch (Throwable ignored) {
        }
        try {
            lg = n.getLargeIcon();
        } catch (Throwable ignored) {
        }
        o.put("icon_small_b64", ctx == null ? "" : iconB64(ctx, sm, pkg, 96));
        o.put("icon_large_b64", ctx == null ? "" : iconB64(ctx, lg, pkg, 256));

        o.put("noise", isNoise(title, text) || isBurst(sbn.getKey()));
        return o;
    }

    /** MessagingStyle 的会话（Android 7+ 放在 EXTRA_MESSAGES 里，元素是 Bundle） */
    static String messages(Bundle ex) {
        try {
            android.os.Parcelable[] arr = ex.getParcelableArray(Notification.EXTRA_MESSAGES);
            if (arr == null || arr.length == 0) return "";
            JSONArray out = new JSONArray();
            for (android.os.Parcelable p : arr) {
                if (!(p instanceof Bundle)) continue;
                Bundle b = (Bundle) p;
                JSONObject m = new JSONObject();
                m.put("text", str(b.getCharSequence("text")));
                m.put("time", b.getLong("time", 0));
                CharSequence sender = b.getCharSequence("sender");
                if (sender == null) {
                    Object person = b.get("sender_person");
                    if (person instanceof android.app.Person) {
                        sender = ((android.app.Person) person).getName();
                    }
                }
                m.put("sender", str(sender));
                out.put(m);
            }
            return out.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 其余 extras 的文本快照（已知字段之外的东西都留在这，以后好挖） */
    static String dumpExtras(Bundle ex) {
        try {
            JSONObject o = new JSONObject();
            int budget = 20000;
            for (String k : ex.keySet()) {
                if (budget <= 0) break;
                if ("android.messages".equals(k)) continue;      // 已单独存
                Object v = ex.get(k);
                String s;
                if (v instanceof CharSequence) s = v.toString();
                else if (v instanceof CharSequence[]) s = java.util.Arrays.toString((CharSequence[]) v);
                else if (v instanceof Bundle) s = "[Bundle]";
                else if (v instanceof Bitmap) s = "[Bitmap]";
                else if (v instanceof android.os.Parcelable) s = "[" + v.getClass().getSimpleName() + "]";
                else s = String.valueOf(v);
                if (s.length() > 4000) s = s.substring(0, 4000);
                budget -= s.length();
                o.put(k, s);
            }
            return o.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** Icon → 缩放后的位图 → WebP → base64（保留透明通道） */
    static String iconB64(Context ctx, Icon icon, String pkg, int maxPx) {
        if (icon == null) return "";
        Bitmap bm = null;
        try {
            Context pc = ctx;
            try {
                pc = ctx.createPackageContext(pkg, Context.CONTEXT_IGNORE_SECURITY);
            } catch (Throwable ignored) {
            }
            Drawable d = icon.loadDrawable(pc);
            if (d == null) return "";
            int w = d.getIntrinsicWidth();
            int h = d.getIntrinsicHeight();
            if (w <= 0 || h <= 0) {
                w = maxPx;
                h = maxPx;
            }
            float s = Math.min(1f, (float) maxPx / Math.max(w, h));
            w = Math.max(1, Math.round(w * s));
            h = Math.max(1, Math.round(h * s));
            bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(bm);
            d.setBounds(0, 0, w, h);
            d.draw(cv);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            bm.compress(Bitmap.CompressFormat.WEBP, 80, bo);
            return Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        } finally {
            if (bm != null) bm.recycle();
        }
    }

    /**
     * 噪音判定：
     *  1) 系统「XX正在运行」这类占位通知；
     *  2) 同一个 key 在 10 秒内被推 ≥3 次（倒计时、进度条那种高频刷新）。
     * 只影响筛选显示，数据照记不误。
     */
    static boolean isNoise(String title, String text) {
        String t = title == null ? "" : title;
        String x = text == null ? "" : text;
        return t.contains("正在运行") || t.contains("正在后台运行") || t.contains("在后台运行")
                || x.contains("点按即可了解详情");
    }

    /** key -> {窗口起点, 次数}；只在内存里，进程重启后重新计数 */
    private static final java.util.LinkedHashMap<String, long[]> BURST =
            new java.util.LinkedHashMap<String, long[]>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, long[]> e) {
                    return size() > 500;
                }
            };

    /** 同一个 key 10 秒内重复 ≥3 次 → 视为高频刷新的噪音 */
    static boolean isBurst(String key) {
        if (key == null || key.isEmpty()) return false;
        long now = System.currentTimeMillis();
        synchronized (BURST) {
            long[] st = BURST.get(key);
            if (st == null || now - st[0] > 10_000L) {
                BURST.put(key, new long[]{now, 1});
                return false;
            }
            st[1]++;
            return st[1] >= 3;
        }
    }

    static String str(Object o) {
        if (o == null) return "";
        String s = String.valueOf(o);
        return s.length() > STR_MAX ? s.substring(0, STR_MAX) : s;
    }

    static boolean isEnabled(Context ctx) {
        String flat = Settings.Secure.getString(ctx.getContentResolver(), "enabled_notification_listeners");
        return flat != null && flat.contains(ctx.getPackageName());
    }
}
