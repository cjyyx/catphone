package com.cjy.catphone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * 前台服务：一条 WebSocket 连主机，收命令、回结果、传文件。
 *
 * 三条铁律（都是实测踩出来的，动代码前先看）：
 * 1) 主线程只跑 Handler 调度，绝不做文件 IO —— 主线程一旦卡在 open() 上，重连就再也不跑了。
 * 2) 不调 Log.i/Log.w —— HyperOS 后台限流时 Log.i 阻塞在 native 锁上会钉死主线程。
 * 3) 每次连接都有 20 秒看门狗 —— OkHttp 偶发既不回调 onOpen 也不回调 onFailure，没有看门狗线程就永久卡住。
 *
 * 职责就三件：连上 / 收命令转给 Ops / 收发文件。别的都不在这里做。
 */
public class AgentService extends Service {

    /** App 界面读这个显示状态。 */
    static volatile String status = "已停止";
    static volatile AgentService INST;

    private static final int BLOCK = 131072;          // 与服务端一致的块大小
    /** 发送队列水位上限（OkHttp 硬上限 16MiB，这里留一半余量） */
    private static final long QUEUE_HIGH = 8L * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 20000;
    private static final int BACKOFF_MAX_MS = 30000;

    private final Handler H = new Handler(Looper.getMainLooper());
    /** 命令执行：与网络线程隔离，单条命令卡死不影响连接。 */
    private final ExecutorService cmds = Executors.newFixedThreadPool(3);
    /** 落盘（日志/状态/接收的文件）：全在这一条线程，主线程永不碰文件。 */
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    /**
     * 日志先攒在内存里，由 io 线程每 5 秒批量落盘。
     * 这样 log() 对调用方零阻塞（不会像以前那样每条都开文件句柄 + fsync），
     * 也不用为日志单独养一条线程 —— 之前分两条是为了防「日志被大文件写堵住」，
     * 批量化之后同样效果，还少一条常驻线程。
     */
    private final java.util.concurrent.ConcurrentLinkedQueue<String> logQueue =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    private OkHttpClient client;
    private volatile WebSocket ws;
    private volatile boolean running;
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private int backoff = 2000;
    /** 最后一次收到主机任何帧的时间：僵尸连接的判据 */
    private volatile long lastRecv = 0;

    // 正在接收的「主机下发文件」
    private final AtomicReference<ByteArrayOutputStream> downBuf = new AtomicReference<>();
    private volatile String downPath = "";
    private volatile String downTid = "";

    // ------------------------------------------------------------------ 生命周期

    // 注：曾经持 PARTIAL_WAKE_LOCK 想防 Doze，实测压不住 HyperOS（照样 cgroup.freeze=1），
    // 只剩「灭屏时白耗电」这一个副作用，已删除。灭屏保活只能靠用户设「省电策略=无限制」。

    @Override
    public void onCreate() {
        super.onCreate();
        INST = this;
        channel();
        startForegroundCompat();
        H.post(this::ensureGhost);
        H.postDelayed(FLUSH_LOG, 5000);
        // 服务重启不能顺手就锁（用户会看到「明明还没到间隔又被锁了」）：
        // 把「已处理节点」初始化成此刻最近的那个节点，补锁就只对之后的节点生效。
        handledNodeAt = LockSched.lastNodeAt(LockSched.windows(this), System.currentTimeMillis());
        H.postDelayed(this::armLock, 1000);
    }

    /**
     * 1x1 透明悬浮窗。
     * 为什么非要它：Android 14+ 禁止后台进程启动 Activity（logcat: "Background activity launch blocked!"），
     * 系统判据里有 callingUidHasNonAppVisibleWindow —— 有个可见悬浮窗才放行。
     * 相机/录音必须靠前台 Activity 做，所以这扇门必须先撬开。
     */
    private android.view.View ghost;

    private void ensureGhost() {
        if (Build.VERSION.SDK_INT < 26 || ghost != null) return;
        if (!android.provider.Settings.canDrawOverlays(this)) {
            log("没有悬浮窗权限，相机/录音会起不了前台 Activity");
            return;
        }
        try {
            android.view.WindowManager wm = (android.view.WindowManager) getSystemService(WINDOW_SERVICE);
            android.view.View v = new android.view.View(this);
            android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                    1, 1, android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    android.graphics.PixelFormat.TRANSLUCENT);
            lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
            lp.x = 0;
            lp.y = 0;
            wm.addView(v, lp);
            ghost = v;
            log("悬浮窗已就位（后台拉起前台 Activity 的通行证）");
        } catch (Throwable t) {
            log("悬浮窗创建失败：" + t);
        }
    }

    // ------------------------------------------------------------------ 定时锁定

    /**
     * 定时锁定：**按时间节点锁**，不轮询。
     *
     * 每轮只做两件事：①到点就锁（没锁才锁）②算出下一个节点的绝对时刻，直接睡到那一刻。
     * 节点由 LockSched.nextNodeAt() 按「每段 start + k*interval」算出来，
     * 所以「每 5 分钟锁一次」就是真的每 5 分钟锁一次，中间不会有任何别的东西抢锁。
     *
     * 为什么不注册 ACTION_SCREEN_ON 去抢锁：那会让「解锁即被锁」，间隔形同虚设
     * （实测过：用户把间隔改成 5 分钟，仍然一解锁就被锁）。亮屏不参与锁的决定。
     */
    private final Runnable lockTick = new Runnable() {
        @Override
        public void run() {
            try {
                String r = LockSched.fireDue(AgentService.this);
                log("定时锁：" + r);
                handledNodeAt = LockSched.lastNodeAt(
                        LockSched.windows(AgentService.this), System.currentTimeMillis());
            } catch (Throwable t) {
                log("定时锁检查异常：" + t);
            }
            armLock();      // 开完火就排下一个节点
        }
    };

    /**
     * 已经处理过的最晚节点（墙钟毫秒）。心跳里的漏节点自愈靠它去重。
     *
     * 为什么需要：postDelayed 走的是 uptime 时钟，设备深度休眠时那个钟停走，
     * 到点会被整体推后（实测：22:31 排的 00:15 节点，实际 00:25:43 才开火，
     * 中间三个节点根本不存在定时器）。所以挂在 5 秒一拍的日志定时器上顺手比一次，
     * 越过未处理节点且屏幕亮着没锁就立刻补锁。
     */
    private long handledNodeAt = Long.MIN_VALUE;

    private void catchUpLock() {
        try {
            if (!LockSched.enabled(this)) return;
            java.util.List<LockSched.Win> ws = LockSched.windows(this);
            long now = System.currentTimeMillis();
            long node = LockSched.lastNodeAt(ws, now);
            if (node == Long.MIN_VALUE || node <= handledNodeAt) return;
            if (!LockSched.inAnyWindow(ws, LockSched.nowMin())) return;
            if (LockSched.locked(this)) {
                // 灭屏/已在锁屏界面：这个节点本来就不用主动锁，记下别再重复判
                if (node > handledNodeAt) handledNodeAt = node;
                return;
            }
            String r = LockSched.lockOnce(this);
            log("补锁：节点 " + LockSched.fmtTime(node)
                    + " 迟到 " + Math.max(0, (now - node) / 1000) + "s → " + r);
            handledNodeAt = node;
        } catch (Throwable t) {
            log("补锁异常：" + t);
        }
    }

    /**
     * 只排节点、不开火。
     *
     * 服务重启（装包、被系统杀掉后 START_STICKY 拉回）、用户改设置，都走这里：
     * 直接把下一次执行排到下一个节点上。**不能顺手先 fireDue 一次** ——
     * 否则每重启一次就无故锁一次屏，用户会看到「明明还没到 5 分钟又被锁了」。
     */
    private void armLock() {
        H.removeCallbacks(lockTick);
        H.postDelayed(lockTick, Math.max(1000L, LockSched.msToNextNode(this)));
    }

    /**
     * 设置变了（启用/停用、改时段、改间隔）立刻重算下一个节点，别干等上一轮睡好的时刻
     * —— 否则改完间隔要等旧节点到了才生效，看起来像没反应。
     */
    static void kickLock() {
        AgentService s = INST;
        if (s == null) return;
        s.H.post(s::armLock);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        log("onStartCommand startId=" + startId + " intent=" + (intent == null ? "null" : "obj"));
        running = true;
        H.post(this::connect);
        if (intent != null && "lock_kick".equals(intent.getAction())) {
            H.post(this::armLock);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        // 证据：Service 一死，Handler 消息全清、socket 关掉，服务端立刻看到 1006
        log("!!! Service onDestroy 被系统/外部调用");
        running = false;
        H.removeCallbacksAndMessages(null);
        WebSocket w = ws;
        ws = null;
        if (w != null) {
            try {
                w.close(1000, "service stop");
            } catch (Throwable ignored) {
            }
        }
        INST = null;
        status = "已停止";
        flushLog();          // 进程要没了，最后一批日志直接写掉（异步来不及）
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------ 连接（Handler 事件驱动）

    private final Runnable RETRY = this::connect;

    /**
     * 应用层心跳 + 僵尸连接自救。
     * 为什么需要它：TCP 半开时 OkHttp 不会回调 onFailure，ws 引用还非空，
     * connect() 看到 ws != null 就直接 return —— 于是永远不重连。实测卡死 5 分钟以上。
     * 所以自己数着：45 秒没收到主机任何帧就当它死了，主动 cancel 重来。
     */
    private final Runnable HEARTBEAT = new Runnable() {
        public void run() {
            if (!running) return;
            WebSocket w = ws;
            if (w != null) {
                long idle = System.currentTimeMillis() - lastRecv;
                if (idle > 90000) {
                    log("90s 没收到主机消息，判定连接已死（僵尸连接）");
                    ws = null;
                    try {
                        w.cancel();
                    } catch (Throwable ignored) {
                    }
                    retry("心跳超时");
                } else if (idle > 20000) {
                    // 主动发应用层 ping 续命。OkHttp 的 pingInterval 和服务端 websocket 的 ping
                    // 都是**控制帧**，OkHttp 不会把它们交给 onMessage，所以 lastRecv 不会刷新 ——
                    // 空闲时会被自己的 90s 判据误杀健康连接（服务端只看到 close=1006）。
                    // 发文本帧 → 服务端回 {"type":"pong"} 文本帧 → onMessage 刷新 lastRecv。
                    try {
                        sendJson(new JSONObject().put("type", "ping"));
                        log("空闲 " + idle + "ms，发应用层 ping 续命");
                    } catch (Throwable t) {
                        log("ping 发送失败：" + t);
                    }
                } else {
                    log("连接存活 idleMs=" + idle);
                }
            }
            H.postDelayed(this, 15000);
        }
    };

    private void connect() {
        if (!running || ws != null) return;
        if (!connecting.compareAndSet(false, true)) return;   // 已有一次尝试在飞
        try {
            if (client == null) client = Http.client(this);
            String url = url();
            ws = client.newWebSocket(new Request.Builder().url(url).build(), new WsListener());
            // 看门狗：20 秒还没 onOpen 就判这次尝试死亡
            H.postDelayed(this::watchdog, CONNECT_TIMEOUT_MS);
        } catch (Throwable t) {
            retry("建连接失败：" + t);
        }
    }

    private void watchdog() {
        log("watchdog 触发 connecting=" + connecting.get());
        if (!connecting.get()) return;
        log("连接 " + (CONNECT_TIMEOUT_MS / 1000) + "s 无响应，放弃本次尝试");
        WebSocket w = ws;
        ws = null;
        if (w != null) {
            try {
                w.cancel();
            } catch (Throwable ignored) {
            }
        }
        retry("连接超时");
    }

    private void retry(String why) {
        connecting.set(false);
        ws = null;
        if (!running) return;
        log("断开（" + why + "），" + backoff / 1000 + "s 后重连");
        setStatus("重连中…");
        notifyBar("重连中…");
        H.removeCallbacks(RETRY);
        H.postDelayed(RETRY, backoff);
        backoff = Math.min(backoff * 2, BACKOFF_MAX_MS);
    }

    private String url() {
        String b = Prefs.base(this).trim();
        if (b.startsWith("https://")) b = "wss://" + b.substring(8);
        else if (b.startsWith("http://")) b = "ws://" + b.substring(7);
        else if (!b.startsWith("ws")) b = "wss://" + b;
        if (!b.endsWith("/")) b = b + "/";
        return b;
    }

    private class WsListener extends WebSocketListener {
        @Override
        public void onOpen(WebSocket w, Response r) {
            connecting.set(false);
            backoff = 2000;
            lastRecv = System.currentTimeMillis();
            H.removeCallbacks(HEARTBEAT);
            H.postDelayed(HEARTBEAT, 15000);
            try {
                JSONObject h = new JSONObject();
                h.put("type", "hello");
                h.put("token", Prefs.token(AgentService.this));
                h.put("device", Build.MANUFACTURER + " " + Build.MODEL);
                h.put("android", Build.VERSION.RELEASE);
                h.put("sdk", Build.VERSION.SDK_INT);
                h.put("all_files", android.os.Environment.isExternalStorageManager());
                w.send(h.toString());
                log("已连接 " + url());
                setStatus("已连接 " + Prefs.base(AgentService.this));
                notifyBar("运行中");
            } catch (Exception e) {
                log("hello 发送失败：" + e);
            }
        }

        @Override
        public void onMessage(WebSocket w, String text) {
            lastRecv = System.currentTimeMillis();
            try {
                handleFrame(new JSONObject(text));
            } catch (Throwable t) {
                log("帧处理异常：" + t);
            }
        }

        @Override
        public void onMessage(WebSocket w, ByteString bytes) {
            lastRecv = System.currentTimeMillis();
            // 只做内存拷贝，不碰文件（这是 OkHttp 的读线程，阻塞等于断流）
            ByteArrayOutputStream b = downBuf.get();
            if (b != null) {
                try {
                    b.write(bytes.toByteArray());
                } catch (Throwable ignored) {
                }
            }
        }

        @Override
        public void onFailure(WebSocket w, Throwable t, Response r) {
            retry(String.valueOf(t));
        }

        @Override
        public void onClosed(WebSocket w, int code, String reason) {
            retry("服务端关闭 " + code);
        }
    }

    // ------------------------------------------------------------------ 帧处理

    private void handleFrame(JSONObject m) throws Exception {
        String type = m.optString("type");

        if ("cmd".equals(type)) {
            final String id = m.optString("id");
            final String op = m.optString("op");
            final JSONObject args = m.optJSONObject("args");
            cmds.execute(() -> runCmd(id, op, args));
            return;
        }

        if ("ping".equals(type)) {
            sendJson(new JSONObject().put("type", "pong"));
            return;
        }

        if ("blob_begin".equals(type)) {
            // 主机推文件下来：先建内存缓冲，字节从 binary 帧进来
            downPath = m.optString("path", "");
            downTid = m.optString("tid", m.optString("id", ""));
            int hint = (int) Math.min(Math.max(m.optLong("size", 65536), 1024), 64L * 1024 * 1024);
            downBuf.set(new ByteArrayOutputStream(hint));
            return;
        }

        if ("blob_end".equals(type)) {
            final ByteArrayOutputStream b = downBuf.getAndSet(null);
            final String path = downPath;
            final String tid = downTid.isEmpty() ? m.optString("id") : downTid;
            if (b == null) {
                sendJson(result(tid, false, "没收到文件数据", null));
                return;
            }
            io.execute(() -> {
                try {
                    File f = new File(path);
                    File p = f.getParentFile();
                    if (p != null && !p.exists()) p.mkdirs();
                    FileOutputStream o = new FileOutputStream(f);
                    o.write(b.toByteArray());
                    o.close();
                    JSONObject d = new JSONObject();
                    d.put("path", f.getAbsolutePath());
                    d.put("size", f.length());
                    sendJson(result(tid, true, null, d));
                    log("收到文件 " + f.getAbsolutePath() + " " + f.length() + "B");
                } catch (Throwable t) {
                    sendJson(result(tid, false, "写文件失败：" + t, null));
                }
            });
        }
    }

    private void runCmd(String id, String op, JSONObject args) {
        try {
            JSONObject r = Ops.handle(this, op, args == null ? new JSONObject() : args);
            r.put("type", "result");
            r.put("id", id);
            sendJson(r);
        } catch (Throwable t) {
            sendJson(result(id, false, op + " 失败：" + t, null));
        }
    }

    private JSONObject result(String id, boolean ok, String error, JSONObject data) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "result");
            o.put("id", id);
            o.put("ok", ok);
            if (error != null) o.put("error", error);
            if (data != null) o.put("data", data);
        } catch (Exception ignored) {
        }
        return o;
    }

    private void sendJson(JSONObject o) {
        WebSocket w = ws;
        if (w != null) w.send(o.toString());
    }

    // ------------------------------------------------------------------ 文件上传（手机 → 主机）

    /** pull_up 的实现：分块推给主机。在 cmds 线程里跑，不影响连接线程。 */
    JSONObject sendFile(File f, String tid) throws Exception {
        WebSocket w = ws;
        if (w == null) return Ops.err("没连上主机");
        if (!f.isFile() || !f.canRead()) return Ops.err("读不了：" + f);

        JSONObject h = new JSONObject();
        h.put("type", "blob_begin");
        h.put("tid", tid);
        h.put("size", f.length());
        h.put("path", f.getAbsolutePath());
        if (!w.send(h.toString())) return Ops.err("发送失败（连接已断）");

        FileInputStream in = new FileInputStream(f);
        long sent = 0;
        try {
            byte[] buf = new byte[BLOCK];
            int n;
            int stalls = 0;
            while ((n = in.read(buf)) > 0) {
                // OkHttp 的 WebSocket 发送队列有 16MiB 硬上限（RealWebSocket.MAX_QUEUE_SIZE）：
                // 文件一大就一口气塞爆，send() 返回 false → 传输中断，服务端还在傻等 blob_end。
                // 所以按队列水位节流：超过 8MiB 就等它排空再继续。
                while (w.queueSize() > QUEUE_HIGH) {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    if (++stalls > 12000) return Ops.err("发送超时（对端不收数据）");   // 约 60 秒
                }
                stalls = 0;
                byte[] chunk = (n == BLOCK) ? buf.clone() : Arrays.copyOf(buf, n);
                if (!w.send(ByteString.of(chunk))) return Ops.err("发送中断（连接已断）");
                sent += n;
            }
        } finally {
            in.close();
        }

        JSONObject e = new JSONObject();
        e.put("type", "blob_end");
        e.put("id", tid);
        w.send(e.toString());
        return Ops.ok(new JSONObject().put("path", f.getAbsolutePath()).put("size", sent));
    }

    // ------------------------------------------------------------------ 通知 / 状态 / 日志

    /**
     * 常驻通知能压到多低：前台服务必须有通知（Android 硬规定，没有就会被系统当普通后台服务杀掉），
     * 但可以用 IMPORTANCE_MIN 的静默通道 —— 不响、不弹、不显示角标，只在通知栏最底部折叠着。
     * 想彻底一条都没有，就让用户关掉 App 的通知权限（实测 Android 16 上 isForeground 仍然为 true，
     * 服务照跑，只是通知不渲染）。
     *
     * 通道的重要性一旦创建就改不了，所以这里换新 id 并删掉旧的 LOW 通道。
     */
    private void channel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.deleteNotificationChannel("catphone");
        NotificationChannel c = new NotificationChannel("catphone_quiet", "catphone 运行状态",
                NotificationManager.IMPORTANCE_MIN);
        c.setShowBadge(false);
        c.setSound(null, null);
        c.enableVibration(false);
        c.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        nm.createNotificationChannel(c);
    }

    private Notification build(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, "catphone_quiet")
                : new Notification.Builder(this);
        b.setContentTitle("catphone")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(false)                     // 不显示时间，减少存在感
                .setPriority(Notification.PRIORITY_MIN);
        return b.build();
    }

    /** 只声明 dataSync：相机/录音走前台 Activity，不在这里切 FGS 类型（切了必被 SecurityException 打回）。 */
    private void startForegroundCompat() {
        Notification n = build("连接中…");
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(1, n);
            }
        } catch (Throwable t) {
            try {
                startForeground(1, n);
            } catch (Throwable ignored) {
            }
        }
    }

    private void notifyBar(final String text) {
        io.execute(() -> {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(1, build(text));
            } catch (Throwable ignored) {
            }
        });
    }

    void setStatus(String s) {
        status = s;
        final String t = s;
        io.execute(() -> {
            try {
                FileOutputStream o = new FileOutputStream(new File(getFilesDir(), "status.txt"));
                o.write((t + "\n").getBytes("UTF-8"));
                o.close();
            } catch (Throwable ignored) {
            }
        });
    }

    /** 入队即返回，绝不在这里碰文件（主线程/网络线程调用都安全） */
    void log(String s) {
        if (logQueue.size() > 500) logQueue.poll();   // 防爆：丢最老的，日志不值得拖垮内存
        logQueue.offer(System.currentTimeMillis() + " " + s);
    }

    private final Runnable FLUSH_LOG = new Runnable() {
        public void run() {
            io.execute(AgentService.this::flushLog);
            catchUpLock();      // 5 秒一拍：漏节点自愈，定时器被休眠推后也不至于整段丢
            if (running) H.postDelayed(this, 5000);
        }
    };

    /** 把队列里攒的日志一次写完；io 线程执行 */
    private void flushLog() {
        if (logQueue.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = logQueue.poll()) != null) sb.append(line).append('\n');
        try {
            File f = new File(getFilesDir(), "net.log");
            if (f.length() > 200000) f.delete();
            FileOutputStream o = new FileOutputStream(f, true);
            o.write(sb.toString().getBytes("UTF-8"));
            o.close();
        } catch (Throwable ignored) {
        }
    }
}
