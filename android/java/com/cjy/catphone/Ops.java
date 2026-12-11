package com.cjy.catphone;

import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 命令执行层：主机下发的 op 在这里落地成手机上的真实操作。 */
public class Ops {

    static JSONObject ok(JSONObject data) throws Exception {
        return new JSONObject().put("ok", true).put("data", data);
    }

    /** App 是否处于可见前台（只有这时才敢碰受限的 provider）。 */
    static boolean isVisible(Context ctx) {
        try {
            android.app.ActivityManager.RunningAppProcessInfo info = new android.app.ActivityManager.RunningAppProcessInfo();
            android.app.ActivityManager.getMyMemoryState(info);
            return info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
        } catch (Throwable t) {
            return false;
        }
    }

    static JSONObject err(String msg) throws Exception {
        return new JSONObject().put("ok", false).put("error", msg);
    }

    /** "23:00" → 1380；格式不对返回 -1 */
    static int parseHm(String s) {
        try {
            String[] p = s.trim().split(":");
            if (p.length != 2) return -1;
            int h = Integer.parseInt(p[0].trim());
            int m = Integer.parseInt(p[1].trim());
            if (h < 0 || h > 23 || m < 0 || m > 59) return -1;
            return h * 60 + m;
        } catch (Throwable t) {
            return -1;
        }
    }

    public static JSONObject handle(Context ctx, String op, JSONObject a) throws Exception {
        // Android 15/16：后台 App 读短信/联系人/通话/剪贴板会被系统挂起（不是抛异常，是永久卡住），
        // 一卡就把进程的 binder 线程池吃光。所以这几类只允许 App 在前台时执行。
        if (op.startsWith("sms.") || op.startsWith("contacts.") || op.equals("calllog.list") || op.equals("clip.get")) {
            if (!isVisible(ctx)) {
                return err("「" + op + "」在后台被 Android 系统限制，先把 catphone 打开到前台再执行");
            }
        }
        if ("ls".equals(op)) return ls(ctx, a);
        if ("stat".equals(op)) return stat(a);
        if ("read".equals(op)) return read(a);
        if ("write".equals(op)) return write(a);
        if ("mkdir".equals(op)) return mkdir(a);
        if ("rm".equals(op)) return rm(a);
        if ("mv".equals(op)) return cp(ctx, a, true);
        if ("cp".equals(op)) return cp(ctx, a, false);
        if ("find".equals(op)) return find(a);
        if ("pull_up".equals(op)) return pullUp(ctx, a);
        if ("put_down".equals(op)) return putDown(ctx, a);
        if ("app.list".equals(op)) return appList(ctx, a);
        if ("app.start".equals(op)) return appStart(ctx, a);
        if ("app.stop".equals(op)) return appStop(ctx, a);
        if ("app.uninstall".equals(op)) return appUninstall(ctx, a);
        if ("app.install".equals(op)) return appInstall(ctx, a);
        if ("sh.exec".equals(op)) return shExec(a);
        // 通用「跳到任意界面」：action / data / component / extras / flags 全透传
        if ("intent.start".equals(op)) return intentStart(ctx, a);
        // 只读 Settings（global/secure/system）：查 adb_wifi_enabled 这类状态，不用无权限
        if ("sys.get".equals(op)) return sysGet(ctx, a);

        if ("info".equals(op)) return info(ctx);
        // 通知历史库（落盘在手机本地，主机远程查）
        if ("notify.list".equals(op)) return ok(NotifyDb.get(ctx).query(new JSONObject().put("limit", a.optInt("limit", 100))));
        if ("notify.query".equals(op)) return ok(NotifyDb.get(ctx).query(a));
        if ("notify.stats".equals(op)) return ok(NotifyDb.get(ctx).stats());
        if ("notify.jump".equals(op)) {
            // 验证/远程触发「点按跳转」：走跟界面完全一样的 PendingIntent 路径
            String key = a.optString("key", "");
            long jumpId = a.optLong("id", 0);
            if (key.isEmpty() && jumpId > 0) {
                key = NotifyDb.get(ctx).detail(jumpId).optString("key", "");
            }
            if (key.isEmpty()) return err("需要 key 或 id");
            android.app.PendingIntent pi = NotiListener.pendingFor(key);
            if (pi == null) {
                return err("内存里没有这条通知的跳转凭证（catphone 或原 App 重启过）");
            }
            try {
                pi.send();
                return ok(new JSONObject().put("jumped", true).put("key", key));
            } catch (Throwable t) {
                return err("send() 失败：" + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
        if ("notify.detail".equals(op)) {
            long id = a.optLong("id", 0);
            JSONObject d = NotifyDb.get(ctx).detail(id);
            if (d.length() == 0) return err("没有这条记录：id=" + id);
            return ok(d);
        }
        if ("notify.status".equals(op)) {
            JSONObject d = new JSONObject();
            d.put("enabled", NotiListener.isEnabled(ctx));       // 系统里有没有授权
            d.put("connected", NotiListener.CONNECTED);          // listener 有没有真绑上
            d.put("last_post", NotiListener.LAST_POST);          // 最后一次收到通知的时间
            d.put("total_post", NotiListener.TOTAL_POST);        // 本次进程收到多少条
            d.put("db_total", NotifyDb.get(ctx).stats().optInt("total"));
            d.put("filtered", Filters.FILTERED);                 // 本次进程被过滤规则挡掉的条数
            return ok(d);
        }
        if ("filters.set".equals(op)) {
            // 供脚本/自测用：整体替换规则（传 JSON 数组）
            org.json.JSONArray arr = a.optJSONArray("rules");
            if (arr == null) return err("需要 rules 数组");
            java.util.List<Filters.Rule> rs = new java.util.ArrayList<>();
            for (int i = 0; i < arr.length(); i++) rs.add(Filters.Rule.fromJson(arr.getJSONObject(i)));
            Filters.save(ctx, rs);
            return ok(new JSONObject().put("rules", rs.size()));
        }
        if ("notify.import".equals(op)) {
            String path = a == null ? "" : a.optString("path", "");
            if (path.isEmpty()) return err("需要 path（手机上的快照库路径）");
            int n = NotifyDb.get(ctx).importFrom(path);
            if (n < 0) return err("导入失败（路径或库格式不对）");
            return ok(new JSONObject().put("imported", n));
        }
        if ("notify.purge".equals(op)) {
            java.util.List<Filters.Rule> rules = Filters.list(ctx);
            boolean yes = a != null && a.optBoolean("yes", false);
            if (!yes) {
                int n = NotifyDb.get(ctx).countByRules(ctx, rules);
                if (n < 0) return err("统计失败");
                return ok(new JSONObject().put("matched", n).put("rules", rules.size()).put("deleted", 0));
            }
            int n = NotifyDb.get(ctx).purgeByRules(ctx, rules);
            if (n < 0) return err("清理失败");
            return ok(new JSONObject().put("deleted", n).put("rules", rules.size()));
        }
        // 「清空全库」接口已按用户要求移除，删数据只能走 notify.purge（按规则）
        if ("ui.dump".equals(op)) {
            // 全量 UI 树：所有节点 + 状态位 + 动作表 + 窗口层
            JSONObject ui = KeepAlive.dumpUiBlocking();
            if (ui == null) {
                return err("读不到界面：无障碍服务未连接或读树超时（检查设置里 catphone 无障碍开关）");
            }
            return ok(ui);
        }
        if ("ui.act".equals(op)) {
            String action = a.optString("action", "");
            JSONObject spec = a.optJSONObject("spec");
            JSONObject r = KeepAlive.actBlocking(action, spec, a.optString("arg", null));
            if (r == null) return err("操作失败：无障碍服务未连接或等待主线程超时");
            return ok(r);
        }
        if ("ui.global".equals(op)) {
            JSONObject r = KeepAlive.globalBlocking(a.optString("name", ""));
            if (r == null) return err("操作失败：无障碍服务未连接或等待主线程超时");
            return ok(r);
        }
        if ("screen.dump".equals(op)) {
            // 无障碍读屏：拿所有窗口的文字节点。不依赖 App 在前台（服务本身由系统绑定）
            JSONArray nodes = KeepAlive.dumpNodesBlocking();
            if (nodes == null) {
                return err("读不到屏幕：无障碍服务未连接（设置里 catphone 的无障碍开关是否开着），或读窗口超时");
            }
            return ok(new JSONObject().put("nodes", nodes).put("count", nodes.length()));
        }
        if ("screen.shot".equals(op)) {
            // 无障碍自带截屏（API 30+，无弹窗授权）。返回 JPEG 的 base64，不落手机盘。
            int q = a == null ? 80 : a.optInt("quality", 80);
            int mw = a == null ? 0 : a.optInt("max_width", 0);
            JSONObject shot = KeepAlive.shotBlocking(q, mw);
            if (shot.has("err")) return err(shot.optString("err"));
            return ok(shot);
        }
        if ("ui.gesture".equals(op)) {
            // 坐标级手势：tap / swipe / pinch。给「没有可点节点」的界面用
            JSONObject spec = a == null ? null : a.optJSONObject("spec");
            if (spec == null) return err("需要 spec（{\"type\":\"tap\",\"x\":..,\"y\":..} 这种）");
            JSONObject g = KeepAlive.gestureBlocking(spec);
            if (!g.optBoolean("ok")) return err(g.optString("error", "手势执行失败"));
            return ok(g);
        }
        if ("clip.get".equals(op)) return clipGet(ctx);
        if ("clip.set".equals(op)) return clipSet(ctx, a);
        // 相机 / 录音：Android 14+ 禁止后台访问，交给前台 Activity 做
        if ("camera.photo".equals(op) || "mic.rec".equals(op)) {
            return shutter(ctx, "camera.photo".equals(op) ? "photo" : "rec", a);
        }
        // 短信 / 联系人 / 通话
        if ("sms.list".equals(op)) return Sms.list(ctx, a.optString("box", "inbox"), a.optInt("limit", 100));
        if ("sms.send".equals(op)) return Sms.send(a.getString("to"), a.getString("text"));
        if ("contacts.list".equals(op)) return Sms.contacts(ctx, a.optInt("limit", 500));
        if ("calllog.list".equals(op)) return Sms.calllog(ctx, a.optInt("limit", 100));
        // ---- 定时锁定（设备管理器 force-lock）----
        // 供主机侧验收：逻辑判定、授权状态、上次结果都能远程读；
        // lock.check 会真锁屏（等价于点界面上的「立即检查一次」）。
        if ("lock.status".equals(op)) {
            java.util.List<LockSched.Win> ws = LockSched.windows(ctx);
            int nowMin = LockSched.nowMin();
            org.json.JSONArray arr = new org.json.JSONArray();
            for (LockSched.Win w : ws) {
                arr.put(new JSONObject()
                        .put("start", LockSched.fmt(w.start))
                        .put("end", LockSched.fmt(w.end))
                        .put("interval", w.interval)
                        .put("cross_day", w.crossDay())
                        .put("all_day", w.allDay())
                        .put("active", LockSched.inWindow(w.start, w.end, nowMin)));
            }
            JSONObject d = new JSONObject();
            d.put("enabled", LockSched.enabled(ctx));
            d.put("admin", LockSched.adminActive(ctx));
            d.put("windows", arr);
            d.put("count", ws.size());
            // 当前生效的轮询间隔：命中多个时段时取最小的那个；不在时段为 0
            boolean hit = LockSched.inAnyWindow(ws, nowMin);
            d.put("active_interval", hit ? LockSched.minIntervalOfIntervals(ws, nowMin) : 0);
            // 下一个锁屏节点（按「每段 start + k*interval」算出来的绝对时刻）
            long nowMs = System.currentTimeMillis();
            long nextAt = LockSched.nextNodeAt(ws, nowMs);
            d.put("next_node_at", nextAt == Long.MAX_VALUE ? 0 : nextAt);
            d.put("next_node", nextAt == Long.MAX_VALUE ? "" : LockSched.fmtTime(nextAt));
            d.put("next_in_sec", nextAt == Long.MAX_VALUE ? -1 : (nextAt - nowMs) / 1000);
            d.put("now", LockSched.fmt(nowMin));
            d.put("in_window", hit);
            d.put("locked", LockSched.locked(ctx));
            d.put("last_at", LockSched.lastAt(ctx));
            d.put("last_msg", LockSched.lastMsg(ctx));
            return ok(d);
        }
        if ("lock.check".equals(op)) {
            String r = LockSched.tryLock(ctx);
            JSONObject d = new JSONObject();
            d.put("action", r == null ? "" : r);
            d.put("locked", LockSched.locked(ctx));
            d.put("last_msg", LockSched.lastMsg(ctx));
            return ok(d);
        }
        if ("lock.set".equals(op)) {
            boolean en = a != null && a.has("enabled") ? a.optBoolean("enabled") : LockSched.enabled(ctx);
            // 没单独给 interval 的时段用这个默认值
            int dflt = a != null && a.has("interval")
                    ? LockSched.clampInterval(a.optInt("interval", LockSched.DEFAULT_INTERVAL))
                    : LockSched.DEFAULT_INTERVAL;
            java.util.List<LockSched.Win> ws = LockSched.windows(ctx);
            if (a != null && a.has("windows")) {
                // 整体替换：[["23:00","07:00"], ...] 或 [{"start":"23:00","end":"07:00"}, ...]
                org.json.JSONArray arr = a.optJSONArray("windows");
                java.util.List<LockSched.Win> nw = new java.util.ArrayList<>();
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        Object o = arr.opt(i);
                        String s = null, e = null;
                        int iv = dflt;
                        if (o instanceof org.json.JSONArray) {
                            // ["12:00","13:30"] 或 ["12:00","13:30",30]
                            org.json.JSONArray pair = (org.json.JSONArray) o;
                            s = pair.optString(0, "");
                            e = pair.optString(1, "");
                            if (pair.length() > 2 && pair.optInt(2, 0) > 0) iv = pair.optInt(2, dflt);
                        } else if (o instanceof JSONObject) {
                            JSONObject jo = (JSONObject) o;
                            s = jo.optString("start", "");
                            e = jo.optString("end", "");
                            if (jo.optInt("interval", 0) > 0) iv = jo.optInt("interval", dflt);
                        }
                        int sm = parseHm(s == null ? "" : s);
                        int em = parseHm(e == null ? "" : e);
                        if (sm < 0 || em < 0) return err("windows 里时间格式要 HH:mm");
                        nw.add(new LockSched.Win(sm, em, iv));
                    }
                }
                ws = nw;
            } else if (a != null && a.has("start") && a.has("end")) {
                // 只给一对起止 = 整体替换成单个时段
                int sm = parseHm(a.optString("start", ""));
                int em = parseHm(a.optString("end", ""));
                if (sm < 0 || em < 0) return err("时间格式要 HH:mm");
                java.util.List<LockSched.Win> nw = new java.util.ArrayList<>();
                nw.add(new LockSched.Win(sm, em, dflt));
                ws = nw;
            } else if (a != null && a.has("interval")) {
                // 只给 interval = 把所有时段都改成这个间隔（不必重发时段）
                for (LockSched.Win w : ws) w.interval = dflt;
            }
            LockSched.save(ctx, en, ws);
            AgentService.kickLock();   // 改完立刻生效，不用等上一轮 sleep
            org.json.JSONArray back = new org.json.JSONArray();
            for (LockSched.Win w : LockSched.windows(ctx)) back.put(w.text());
            JSONObject d = new JSONObject();
            d.put("enabled", en);
            d.put("count", LockSched.windows(ctx).size());
            d.put("windows", back);
            return ok(d);
        }
        return err("未知命令: " + op);
    }

    // ---------- 文件
    static JSONObject ls(Context ctx, JSONObject a) throws Exception {
        File d = new File(a.optString("path", "/sdcard"));
        File[] list = d.listFiles();
        if (list == null) return err("无法列出 " + d.getAbsolutePath() + "（不存在或无权限）");
        Arrays.sort(list, (x, y) -> x.getName().compareToIgnoreCase(y.getName()));
        JSONArray arr = new JSONArray();
        for (File f : list) {
            JSONObject o = new JSONObject();
            o.put("name", f.getName());
            o.put("dir", f.isDirectory());
            o.put("size", f.length());
            o.put("mtime", f.lastModified());
            o.put("link", isLink(f));
            arr.put(o);
        }
        return ok(new JSONObject().put("path", d.getAbsolutePath()).put("entries", arr));
    }

    static boolean isLink(File f) {
        try {
            return !f.getCanonicalPath().equals(f.getAbsolutePath());
        } catch (Exception e) {
            return false;
        }
    }

    static JSONObject stat(JSONObject a) throws Exception {
        File f = new File(a.getString("path"));
        JSONObject o = new JSONObject();
        o.put("path", f.getAbsolutePath());
        o.put("exists", f.exists());
        o.put("dir", f.isDirectory());
        o.put("size", f.length());
        o.put("mtime", f.lastModified());
        o.put("readable", f.canRead());
        o.put("writable", f.canWrite());
        o.put("free", new StatFs(f.exists() ? (f.isDirectory() ? f.getPath() : f.getParent()) : "/sdcard").getAvailableBytes());
        return ok(o);
    }

    static final int INLINE_MAX = 3 * 1024 * 1024;

    static JSONObject read(JSONObject a) throws Exception {
        File f = new File(a.getString("path"));
        if (!f.isFile()) return err("不是文件: " + f);
        if (f.length() > INLINE_MAX) return err("文件 " + f.length() + " 字节超过内联上限，用 get 走大文件通道");
        byte[] b = new byte[(int) f.length()];
        try (FileInputStream in = new FileInputStream(f)) {
            int off = 0, n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
        }
        return ok(new JSONObject()
                .put("b64", android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP))
                .put("size", b.length));
    }

    static JSONObject write(JSONObject a) throws Exception {
        File f = new File(a.getString("path"));
        byte[] b = android.util.Base64.decode(a.getString("b64"), android.util.Base64.NO_WRAP);
        File p = f.getParentFile();
        if (p != null && !p.exists()) p.mkdirs();
        try (FileOutputStream out = new FileOutputStream(f, a.optBoolean("append", false))) {
            out.write(b);
        }
        return ok(new JSONObject().put("path", f.getAbsolutePath()).put("bytes", b.length));
    }

    static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** 跑一条 shell 命令，返回 stdout。递归类文件操作走它，别在 App 线程里碰 FUSE。 */
    static String sh(String cmd, int timeoutMs) throws Exception {
        Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
        try {
            String out = new String(Http.readAll(p.getInputStream()), "UTF-8");
            if (!p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                throw new Exception("shell 超时: " + cmd);
            }
            String errs = new String(Http.readAll(p.getErrorStream()), "UTF-8");
            if (p.exitValue() != 0) throw new Exception(errs.isEmpty() ? "exit " + p.exitValue() : errs.trim());
            return out;
        } finally {
            p.destroy();
        }
    }

    static JSONObject mkdir(JSONObject a) throws Exception {
        String path = a.getString("path");
        sh("mkdir -p " + q(path), 15000);
        return ok(new JSONObject().put("path", path));
    }

    static JSONObject rm(JSONObject a) throws Exception {
        String path = a.getString("path");
        File f = new File(path);
        if (!f.exists()) return err("不存在: " + path);
        if (f.isDirectory() && !a.optBoolean("recursive", false)) {
            String[] kids = f.list();
            if (kids != null && kids.length > 0) return err("目录非空，加 recursive 才删");
        }
        sh("rm -rf " + q(path) + " 2>/dev/null || true", 60000);
        return ok(new JSONObject().put("path", path).put("exists", new File(path).exists()));
    }


    static JSONObject cp(Context ctx, JSONObject a, boolean move) throws Exception {
        String src = a.getString("src");
        String dst = a.getString("dst");
        if (!new File(src).exists()) return err("源不存在: " + src);
        sh((move ? "mv -f " : "cp -rf ") + q(src) + " " + q(dst), 300000);
        return ok(new JSONObject().put("dst", dst));
    }


    static JSONObject find(JSONObject a) throws Exception {
        String base = a.optString("path", "/sdcard");
        String pat = a.optString("pattern", "").replace("'", "").replace("\"", "");
        int max = a.optInt("max", 200);
        if (max <= 0 || max > 2000) max = 200;
        String cmd = "find " + q(base) + " -maxdepth 8 "
                + (pat.isEmpty() ? "-type f " : "-iname '*" + pat + "*' ")
                + "2>/dev/null | head -n " + max;
        String out = sh(cmd, 90000);
        JSONArray arr = new JSONArray();
        for (String line : out.split("\n")) if (!line.trim().isEmpty()) arr.put(line.trim());
        return ok(new JSONObject().put("paths", arr));
    }

    // ---------- 相机 / 录音（必须由前台 Activity 承载）
    static JSONObject shutter(Context ctx, String mode, JSONObject a) throws Exception {
        File res = new File(ctx.getFilesDir(), Shutter.RESULT_FILE);
        res.delete();
        Intent i = new Intent(ctx, Shutter.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra("mode", mode);
        i.putExtra("args", a.toString());
        ctx.startActivity(i);

        long deadline = System.currentTimeMillis() + 25000;
        while (System.currentTimeMillis() < deadline) {
            if (res.exists()) {
                JSONObject r = new JSONObject(new String(readBytes(res), "UTF-8"));
                if (!r.optBoolean("ok")) return err(r.optString("error", "未知错误"));
                JSONObject d = new JSONObject();
                d.put("path", r.optString("path"));
                d.put("size", r.optLong("size", 0));
                if (r.has("facing")) d.put("facing", r.optString("facing"));
                if (r.has("seconds")) d.put("seconds", r.optInt("seconds"));
                return ok(d);
            }
            Thread.sleep(250);
        }
        return err("前台拍照/录音超时（把 catphone 打开到前台再试）");
    }

    static byte[] readBytes(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toByteArray();
    }

    // ---------- 大文件通道
    /** 待下发的 tid -> 目标路径（AgentService 收到 blob_begin 时取） */
    static final java.util.Map<String, String> pendingDown = new java.util.concurrent.ConcurrentHashMap<>();

    static JSONObject pullUp(Context ctx, JSONObject a) throws Exception {
        File f = new File(a.getString("path"));
        if (!f.isFile() || !f.canRead()) return err("读不了: " + f);
        AgentService svc = AgentService.INST;
        if (svc == null) return err("服务没在跑");
        return svc.sendFile(f, a.getString("tid"));
    }

    /** 只登记目标路径；真正的字节由 WebSocket 的 binary 帧写进来。 */
    static JSONObject putDown(Context ctx, JSONObject a) throws Exception {
        String tid = a.getString("tid");
        String path = a.getString("path");
        File f = new File(path);
        File p = f.getParentFile();
        if (p != null && !p.exists()) p.mkdirs();
        pendingDown.put(tid, path);
        return ok(new JSONObject().put("path", path).put("ready", true));
    }

    // ---------- 应用
    static JSONObject appList(Context ctx, JSONObject a) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        boolean third = a.optBoolean("third_party", false);
        List<ApplicationInfo> apps = pm.getInstalledApplications(PackageManager.GET_META_DATA);
        JSONArray arr = new JSONArray();
        for (ApplicationInfo ai : apps) {
            boolean sys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            if (third && sys) continue;
            JSONObject o = new JSONObject();
            o.put("pkg", ai.packageName);
            o.put("label", String.valueOf(pm.getApplicationLabel(ai)));
            o.put("system", sys);
            o.put("uid", ai.uid);
            arr.put(o);
        }
        return ok(new JSONObject().put("packages", arr).put("count", arr.length()));
    }

    static JSONObject appStart(Context ctx, JSONObject a) throws Exception {
        String pkg = a.getString("pkg");
        Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) return err("该包没有启动入口: " + pkg);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
        return ok(new JSONObject().put("pkg", pkg).put("started", true));
    }

    static JSONObject appStop(Context ctx, JSONObject a) throws Exception {
        String pkg = a.getString("pkg");
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        am.killBackgroundProcesses(pkg);
        return ok(new JSONObject().put("pkg", pkg));
    }

    static JSONObject appUninstall(Context ctx, JSONObject a) throws Exception {
        String pkg = a.getString("pkg");
        Intent i = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
        return ok(new JSONObject().put("pkg", pkg).put("note", "手机上会弹确认框，需要你点一下"));
    }

    static JSONObject appInstall(Context ctx, JSONObject a) throws Exception {
        String path = a.getString("path");
        File f = new File(path);
        if (!f.isFile()) return err("APK 不存在: " + f);
        // 非 root 只能弹系统安装器；file:// 在 targetSdk 24+ 会被拦，走自己的 provider
        Uri uri = Uri.parse("content://com.cjy.catphone.apk/x?p=" + Uri.encode(f.getAbsolutePath()));
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ctx.startActivity(i);
        return ok(new JSONObject().put("path", f.getAbsolutePath()).put("note", "已拉起系统安装器，需要你确认"));
    }

    // ---------- 通用跳转（任意界面） ----------
    /**
     * intent.start —— 把主机下发的 Intent 原样发出去，用来跳任意界面/拉起任意 App 组件。
     *
     * args:
     *   action   "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
     *   data     "package:xxx" / "https://…"（可选）
     *   pkg      限定包名（可选，单独用时等于 setPackage）
     *   cls      "com.android.settings/.SubSettings" 或 "包名/全类名"（可选，给了就 setComponent）
     *   category 追加分类（可选）
     *   extras   {"k":"v","n":123,"b":true}（可选，按值类型自动 int/long/bool/string）
     *   flags    整数（可选）
     *   flag_names  ["NEW_TASK","CLEAR_TOP","CLEAR_TASK","NO_ANIMATION","TASK_ON_HOME","REORDER_TO_FRONT"]
     *   dry      true = 只解析不启动，回报能不能找到接收者（排查 MIUI 组件名时用）
     */
    static JSONObject intentStart(Context ctx, JSONObject a) throws Exception {
        Intent i = new Intent();
        String act = a.optString("action", "");
        if (!act.isEmpty()) i.setAction(act);
        String data = a.optString("data", "");
        if (!data.isEmpty()) i.setData(Uri.parse(data));

        String pkg = a.optString("pkg", "");
        String cls = a.optString("cls", "");
        if (!cls.isEmpty()) {
            android.content.ComponentName cn = cls.contains("/")
                    ? android.content.ComponentName.unflattenFromString(cls)
                    : new android.content.ComponentName(pkg, cls);
            if (cn == null) return err("component 解析失败: " + cls);
            i.setComponent(cn);
        } else if (!pkg.isEmpty()) {
            i.setPackage(pkg);
        }

        String cat = a.optString("category", "");
        if (!cat.isEmpty()) i.addCategory(cat);

        int flags = a.optInt("flags", 0);
        JSONArray fn = a.optJSONArray("flag_names");
        if (fn != null) {
            for (int k = 0; k < fn.length(); k++) flags |= flagOf(fn.optString(k, ""));
        }
        i.addFlags(flags | Intent.FLAG_ACTIVITY_NEW_TASK);

        JSONObject ex = a.optJSONObject("extras");
        if (ex != null) {
            java.util.Iterator<String> it = ex.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = ex.opt(k);
                if (v instanceof Boolean) i.putExtra(k, (Boolean) v);
                else if (v instanceof Integer) i.putExtra(k, (Integer) v);
                else if (v instanceof Long) i.putExtra(k, (Long) v);
                else if (v instanceof Double) i.putExtra(k, (Double) v);
                else i.putExtra(k, String.valueOf(v));
            }
        }

        JSONObject d = new JSONObject();
        d.put("action", i.getAction() == null ? "" : i.getAction());
        d.put("data", i.getDataString() == null ? "" : i.getDataString());
        d.put("component", i.getComponent() == null ? "" : i.getComponent().flattenToString());
        d.put("pkg", i.getPackage() == null ? "" : i.getPackage());
        d.put("flags", i.getFlags());

        boolean dry = a != null && a.optBoolean("dry", false);
        if (dry) {
            android.content.pm.ResolveInfo ri = ctx.getPackageManager().resolveActivity(i, 0);
            d.put("resolved", ri == null || ri.activityInfo == null ? ""
                    : ri.activityInfo.packageName + "/" + ri.activityInfo.name);
            d.put("started", false);
            return ok(d);
        }

        ctx.startActivity(i);
        d.put("started", true);
        return ok(d);
    }

    private static int flagOf(String name) {
        if (name == null) return 0;
        switch (name.trim().toUpperCase()) {
            case "NEW_TASK": return Intent.FLAG_ACTIVITY_NEW_TASK;
            case "CLEAR_TOP": return Intent.FLAG_ACTIVITY_CLEAR_TOP;
            case "CLEAR_TASK": return Intent.FLAG_ACTIVITY_CLEAR_TASK;
            case "SINGLE_TOP": return Intent.FLAG_ACTIVITY_SINGLE_TOP;
            case "NO_ANIMATION": return Intent.FLAG_ACTIVITY_NO_ANIMATION;
            case "TASK_ON_HOME": return Intent.FLAG_ACTIVITY_TASK_ON_HOME;
            case "REORDER_TO_FRONT": return Intent.FLAG_ACTIVITY_REORDER_TO_FRONT;
            case "EXCLUDE_FROM_RECENTS": return Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS;
            default: return 0;
        }
    }

    /** sys.get —— 只读一条 Settings 值（不需要任何权限）。value 为 null 表示没设置过。 */
    static JSONObject sysGet(Context ctx, JSONObject a) throws Exception {
        String ns = a.optString("ns", "global");
        String key = a.getString("key");
        String v;
        if ("secure".equals(ns)) v = Settings.Secure.getString(ctx.getContentResolver(), key);
        else if ("system".equals(ns)) v = Settings.System.getString(ctx.getContentResolver(), key);
        else v = Settings.Global.getString(ctx.getContentResolver(), key);
        JSONObject d = new JSONObject();
        d.put("ns", ns);
        d.put("key", key);
        d.put("value", v == null ? JSONObject.NULL : v);
        return ok(d);
    }

    // ---------- shell / 系统
    static JSONObject shExec(JSONObject a) throws Exception {
        String cmd = a.getString("cmd");
        Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
        byte[] out = Http.readAll(p.getInputStream());
        byte[] errb = Http.readAll(p.getErrorStream());
        int code = p.waitFor();
        return ok(new JSONObject()
                .put("stdout", new String(out, "UTF-8"))
                .put("stderr", new String(errb, "UTF-8"))
                .put("code", code));
    }

    static JSONObject info(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        o.put("manufacturer", Build.MANUFACTURER);
        o.put("model", Build.MODEL);
        o.put("device", Build.DEVICE);
        o.put("android", Build.VERSION.RELEASE);
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("fingerprint", Build.FINGERPRINT);
        o.put("allFiles", Environment.isExternalStorageManager());
        o.put("accessibility", KeepAlive.enabled(ctx));   // 保活用无障碍服务是否已开
        o.put("deviceAdmin", LockSched.adminActive(ctx));
        StatFs st = new StatFs(Environment.getExternalStorageDirectory().getPath());
        o.put("storage_total", st.getTotalBytes());
        o.put("storage_free", st.getAvailableBytes());
        BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
        o.put("battery", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
        o.put("charging", bm.isCharging());
        o.put("notify_access", NotiListener.isEnabled(ctx));
        o.put("sdcard", Environment.getExternalStorageDirectory().getAbsolutePath());
        try {
            o.put("ip", localIp());
        } catch (Exception e) {
            o.put("ip", "?");
        }
        return ok(o);
    }

    static String localIp() throws Exception {
        List<String> ips = new ArrayList<>();
        java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
        while (en.hasMoreElements()) {
            java.net.NetworkInterface ni = en.nextElement();
            if (!ni.isUp() || ni.isLoopback()) continue;
            java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
            while (addrs.hasMoreElements()) {
                java.net.InetAddress ia = addrs.nextElement();
                if (ia instanceof java.net.Inet4Address) ips.add(ni.getName() + "=" + ia.getHostAddress());
            }
        }
        return String.join(",", ips);
    }

    static JSONObject clipGet(Context ctx) throws Exception {
        // Android 10+ 后台应用读不到别人的剪贴板，系统会直接挡（甚至挂住调用线程），
        // 所以这里只在能拿到时返回，拿不到就明说，不让命令线程卡死。
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            CharSequence t = "";
            if (cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                ClipData.Item it = cm.getPrimaryClip().getItemAt(0);
                t = it.coerceToText(ctx);
            }
            return ok(new JSONObject().put("text", t == null ? "" : t.toString()));
        } catch (Throwable e) {
            return err("后台读剪贴板被系统限制：" + e);
        }
    }

    static JSONObject clipSet(Context ctx, JSONObject a) throws Exception {
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("catphone", a.optString("text", "")));
        return ok(new JSONObject().put("set", true));
    }
}
