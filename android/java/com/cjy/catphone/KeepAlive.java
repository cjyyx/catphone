package com.cjy.catphone;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 无障碍服务：保活 + 读屏 + 节点级操作（一次做到位，不再为「缺某个字段」改版）。
 *
 * 1) 保活：onServiceConnected 拉起连接服务；窗口切换事件里节流自检（60s 一次）
 * 2) 读屏：dumpUi() 输出**全量 UI 树**——所有节点（不只带文字的），带
 *    text/desc/hint/error/paneTitle/tooltip/role、包名、类名、viewId、屏幕坐标、
 *    状态位（可点/可编辑/可滚动/勾选/选中/焦点/禁用/密码/不可见）、inputType、
 *    maxTextLength、子节点数、支持的 action 列表，外加窗口层信息（类型/层级/活动/包名/边界）。
 *    配置里 canRetrieveWindowContent=true + flagRetrieveInteractiveWindows。
 * 3) 操作：performAction 系列——click/long_click/set_text/focus/select/expand/collapse/
 *    dismiss/scroll_forward/scroll_backward/copy/paste，以及 global（back/home/recents/
 *    通知栏/快捷设置/电源菜单/锁屏）。定位方式：text / id / desc / contains / index。
 *
 * 4) 像素：shotBlocking() 走无障碍自带的 takeScreenshot()（API 30+，**无弹窗授权**），
 *    输出 JPEG。不再需要 MediaProjection 或 adb/shell——那条老结论已作废。
 * 5) 手势：gestureBlocking() 用 dispatchGesture 做坐标级 tap/swipe/pinch，
 *    补上「界面上没有可点节点」（游戏、画布、自绘控件）时 node 动作打不到的空。
 *
 * 边界：读屏只给文字与结构；像素只有截屏那一路，且需要 canTakeScreenshot 能力（API 30+）。
 */

public class KeepAlive extends AccessibilityService {

    /** 事件驱动自检的最小间隔：60 秒内的多次窗口切换只查一次 */
    private static final long CHECK_GAP_MS = 60_000L;

    /** 当前活着的服务实例；读屏/操作靠它，没连上就是 null */
    private static volatile KeepAlive INST;

    /** 遍历上限：深度与条数都封顶，否则深列表页会拖死主线程（3000 节点实测仍 <100ms） */
    private static final int MAX_DEPTH = 40;
    private static final int MAX_NODES = 3000;

    /** 动作定位时最多收集多少个同名节点 */
    private static final int MATCH_LIMIT = 32;

    private long lastCheck = 0;

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        INST = this;
        NotiListener.dlog(getApplicationContext(), "keepalive 无障碍服务已连接");
        lastCheck = System.currentTimeMillis();
        kick("无障碍服务连接");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        long now = System.currentTimeMillis();
        if (now - lastCheck < CHECK_GAP_MS) return;
        lastCheck = now;
        // 连接服务还活着就不用管；INST 为 null 说明 Service 已经没了
        if (AgentService.INST == null) kick("事件自检发现连接服务不在");
    }

    @Override
    public void onInterrupt() {
        // 不需要中断处理
    }

    @Override
    public boolean onUnbind(Intent intent) {
        INST = null;
        NotiListener.dlog(getApplicationContext(), "keepalive 无障碍服务被解绑（用户关了开关或系统回收）");
        return super.onUnbind(intent);
    }

    private void kick(String why) {
        try {
            Intent i = new Intent(this, AgentService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
            NotiListener.dlog(getApplicationContext(), "keepalive 启动连接服务（" + why + "）");
        } catch (Throwable t) {
            NotiListener.dlog(getApplicationContext(), "keepalive 启动连接服务失败：" + t);
        }
    }

    // ======================= 读屏：全量 UI 树 =======================

    /** 主线程：把当前所有窗口的完整节点树拍平成 JSON */
    static JSONObject dumpUi() {
        KeepAlive s = INST;
        if (s == null) return null;
        JSONObject out = new JSONObject();
        JSONArray nodes = new JSONArray();
        JSONArray wins = new JSONArray();
        try {
            List<AccessibilityWindowInfo> ws = s.getWindows();
            if (ws != null) {
                int wi = 0;
                for (AccessibilityWindowInfo w : ws) {
                    try {
                        JSONObject wo = new JSONObject();
                        wo.put("i", wi);
                        wo.put("type", winType(w.getType()));
                        wo.put("layer", w.getLayer());
                        wo.put("active", w.isActive());
                        wo.put("focused", w.isFocused());
                        Rect wb = new Rect();
                        w.getBoundsInScreen(wb);
                        wo.put("b", rectArr(wb));
                        AccessibilityNodeInfo root = w.getRoot();
                        if (root != null) {
                            String wpkg = str(root.getPackageName());
                            if (!wpkg.isEmpty()) wo.put("pkg", wpkg);
                            wins.put(wo);
                            collect(root, wi, nodes, 0, "w" + wi);
                        } else {
                            wins.put(wo);
                        }
                    } catch (Throwable ignored) {
                    }
                    wi++;
                }
            }
            if (nodes.length() == 0) {
                AccessibilityNodeInfo act = s.getRootInActiveWindow();
                if (act != null) collect(act, 99, nodes, 0, "a");
            }
            out.put("windows", wins);
            out.put("nodes", nodes);
            out.put("count", nodes.length());
            try {
                out.put("screen", new JSONArray()
                        .put(s.getResources().getDisplayMetrics().widthPixels)
                        .put(s.getResources().getDisplayMetrics().heightPixels));
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            NotiListener.dlog(s.getApplicationContext(), "ui.dump 失败：" + t);
        }
        return out;
    }

    /** 递归收集节点；空字段不写，减少体积。path 只作调试用（定位不依赖它） */
    private static void collect(AccessibilityNodeInfo n, int win, JSONArray out, int depth, String path) {
        if (n == null || depth > MAX_DEPTH || out.length() >= MAX_NODES) return;
        try {
            JSONObject o = new JSONObject();
            o.put("p", path);
            o.put("w", win);
            if (depth > 0) o.put("d", depth);

            String text = str(n.getText());
            if (!text.isEmpty()) o.put("t", text);
            String desc = str(n.getContentDescription());
            if (!desc.isEmpty()) o.put("c", desc);
            if (Build.VERSION.SDK_INT >= 26) {
                String hint = str(n.getHintText());
                if (!hint.isEmpty()) o.put("h", hint);
                String tip = str(n.getTooltipText());
                if (!tip.isEmpty()) o.put("tip", tip);
            }
            if (Build.VERSION.SDK_INT >= 28) {
                String pane = str(n.getPaneTitle());
                if (!pane.isEmpty()) o.put("pane", pane);
            }
            String err = str(n.getError());
            if (!err.isEmpty()) o.put("err", err);

            String pkg = str(n.getPackageName());
            if (!pkg.isEmpty()) o.put("k", pkg);
            String cls = str(n.getClassName());
            if (!cls.isEmpty()) o.put("l", cls);
            String id = n.getViewIdResourceName();
            if (id != null && !id.isEmpty()) o.put("i", id);

            Rect b = new Rect();
            n.getBoundsInScreen(b);
            o.put("b", rectArr(b));

            JSONArray f = flags(n);
            if (f.length() > 0) o.put("f", f);
            if (n.getInputType() != 0) o.put("it", n.getInputType());
            if (n.getMaxTextLength() > 0) o.put("ml", n.getMaxTextLength());

            int cnt = n.getChildCount();
            if (cnt > 0) o.put("ch", cnt);
            JSONArray acts = actions(n);
            if (acts.length() > 0) o.put("a", acts);

            out.put(o);
            for (int i = 0; i < cnt && out.length() < MAX_NODES; i++) {
                collect(n.getChild(i), win, out, depth + 1, path + "/" + i);
            }
        } catch (Throwable ignored) {
        }
    }

    private static JSONArray flags(AccessibilityNodeInfo n) {
        JSONArray f = new JSONArray();
        try {
            if (n.isClickable()) f.put("clk");
            if (n.isLongClickable()) f.put("lclk");
            if (n.isEditable()) f.put("edt");
            if (n.isScrollable()) f.put("scr");
            if (n.isCheckable()) f.put("chk");
            if (n.isChecked()) f.put("ckd");
            if (n.isSelected()) f.put("sel");
            if (n.isFocusable()) f.put("foc");
            if (n.isFocused()) f.put("focused");
            if (!n.isEnabled()) f.put("off");
            if (n.isPassword()) f.put("pwd");
            if (!n.isVisibleToUser()) f.put("hidden");
        } catch (Throwable ignored) {
        }
        return f;
    }

    private static JSONArray actions(AccessibilityNodeInfo n) {
        JSONArray a = new JSONArray();
        try {
            List<AccessibilityNodeInfo.AccessibilityAction> list = n.getActionList();
            if (list == null) return a;
            for (AccessibilityNodeInfo.AccessibilityAction ac : list) {
                String name = actionName(ac.getId());
                if (name != null && !a.toString().contains("\"" + name + "\"")) a.put(name);
            }
        } catch (Throwable ignored) {
        }
        return a;
    }

    private static String actionName(int id) {
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.getId()) return "click";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK.getId()) return "long_click";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_FOCUS.getId()) return "focus";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_FOCUS.getId()) return "clear_focus";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SELECT.getId()) return "select";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_SELECTION.getId()) return "clear_selection";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.getId()) return "scroll_forward";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.getId()) return "scroll_backward";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT.getId()) return "set_text";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND.getId()) return "expand";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_COLLAPSE.getId()) return "collapse";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS.getId()) return "dismiss";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY.getId()) return "copy";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE.getId()) return "paste";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CUT.getId()) return "cut";
        if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION.getId()) return "set_selection";
        return null;
    }

    // ======================= 操作：节点级动作 =======================

    /**
     * 主线程：按 text/id/desc 定位节点并执行动作。
     * spec: {text, id, desc, contains(bool), index(第几个匹配, 默认0)}
     * 返回 {ok, applied, node:{...}}；找不到返回 ok=false。
     */
    static JSONObject act(String action, JSONObject spec, String arg) {
        KeepAlive s = INST;
        if (s == null) return null;
        JSONObject r = new JSONObject();
        try {
            // path 优先：dump 里给出的绝对路径，同名元素不会点错
            String path = spec.optString("path", "");
            List<AccessibilityNodeInfo> hits;
            int idx = 0;
            if (!path.isEmpty()) {
                AccessibilityNodeInfo byPath = findByPath(s, path);
                if (byPath == null) {
                    r.put("ok", false);
                    r.put("error", "path 找不到节点：" + path + "（界面变过就重新 dump 一次，path 只在当次界面有效）");
                    return r;
                }
                String why = specMismatch(byPath, spec);
                if (why != null) {
                    r.put("ok", false);
                    r.put("error", "path 指到的节点" + why + "，界面结构可能变了，重新 dump 再试");
                    return r;
                }
                hits = new ArrayList<>();
                hits.add(byPath);
            } else {
                hits = findNodes(s, spec);
                idx = spec.optInt("index", 0);
            }
            if (hits.isEmpty()) {
                r.put("ok", false);
                r.put("error", "没找到目标节点（text/id/desc/class 都不匹配）");
                return r;
            }
            if (idx < 0 || idx >= hits.size()) {
                r.put("ok", false);
                r.put("error", "匹配到 " + hits.size() + " 个节点，index=" + idx + " 越界");
                return r;
            }
            AccessibilityNodeInfo node = hits.get(idx);
            boolean applied;
            if ("click".equals(action)) applied = node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            else if ("long_click".equals(action)) applied = node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK);
            else if ("focus".equals(action)) applied = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            else if ("select".equals(action)) applied = node.performAction(AccessibilityNodeInfo.ACTION_SELECT);
            else if ("expand".equals(action)) applied = node.performAction(AccessibilityNodeInfo.ACTION_EXPAND);
            else if ("collapse".equals(action)) applied = node.performAction(AccessibilityNodeInfo.ACTION_COLLAPSE);
            else if ("dismiss".equals(action)) applied = node.performAction(AccessibilityNodeInfo.ACTION_DISMISS);
            else if ("scroll_forward".equals(action)) applied = node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            else if ("scroll_backward".equals(action)) applied = node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
            else if ("copy".equals(action)) applied = node.performAction(AccessibilityNodeInfo.ACTION_COPY);
            else if ("paste".equals(action)) applied = node.performAction(AccessibilityNodeInfo.ACTION_PASTE);
            else if ("clear".equals(action)) {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                Bundle b0 = new Bundle();
                b0.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "");
                applied = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b0);
            } else if ("set_text".equals(action)) {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                Bundle b = new Bundle();
                b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, arg == null ? "" : arg);
                applied = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
            } else {
                r.put("ok", false);
                r.put("error", "不认识的动作：" + action);
                return r;
            }
            r.put("ok", true);
            r.put("action", action);
            r.put("applied", applied);
            r.put("matched", hits.size());
            r.put("node", describe(node));
        } catch (Throwable t) {
            try {
                r.put("ok", false);
                r.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return r;
    }

    /** 主线程：系统级动作 */
    static JSONObject global(String name) {
        KeepAlive s = INST;
        if (s == null) return null;
        JSONObject r = new JSONObject();
        try {
            int g;
            if ("back".equals(name)) g = GLOBAL_ACTION_BACK;
            else if ("home".equals(name)) g = GLOBAL_ACTION_HOME;
            else if ("recents".equals(name)) g = GLOBAL_ACTION_RECENTS;
            else if ("notifications".equals(name)) g = GLOBAL_ACTION_NOTIFICATIONS;
            else if ("quick_settings".equals(name)) g = GLOBAL_ACTION_QUICK_SETTINGS;
            else if ("power".equals(name)) g = GLOBAL_ACTION_POWER_DIALOG;
            else if ("lock".equals(name)) {
                if (Build.VERSION.SDK_INT < 28) {
                    r.put("ok", false);
                    r.put("error", "锁屏动作需要 Android 9+");
                    return r;
                }
                g = GLOBAL_ACTION_LOCK_SCREEN;
            } else {
                r.put("ok", false);
                r.put("error", "不认识的系统动作：" + name
                        + "（back/home/recents/notifications/quick_settings/power/lock）");
                return r;
            }
            r.put("ok", true);
            r.put("action", name);
            r.put("applied", s.performGlobalAction(g));
        } catch (Throwable t) {
            try {
                r.put("ok", false);
                r.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return r;
    }

    private static List<AccessibilityNodeInfo> findNodes(KeepAlive s, JSONObject spec) {
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        try {
            List<AccessibilityWindowInfo> ws = s.getWindows();
            if (ws != null) {
                for (AccessibilityWindowInfo w : ws) {
                    AccessibilityNodeInfo root = w.getRoot();
                    if (root != null) roots.add(root);
                }
            }
        } catch (Throwable ignored) {
        }
        if (roots.isEmpty()) {
            AccessibilityNodeInfo act = s.getRootInActiveWindow();
            if (act != null) roots.add(act);
        }
        String text = spec.optString("text", "");
        String id = spec.optString("id", "");
        String desc = spec.optString("desc", "");
        String cls = spec.optString("class", "");
        boolean contains = spec.optBoolean("contains", false);
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        for (AccessibilityNodeInfo root : roots) {
            matchAll(root, text, id, desc, cls, contains, 0, out);
            if (out.size() >= MATCH_LIMIT) break;
        }
        return out;
    }

    private static void matchAll(AccessibilityNodeInfo n, String text, String id, String desc, String cls,
                                 boolean contains, int depth, List<AccessibilityNodeInfo> out) {
        if (n == null || depth > MAX_DEPTH || out.size() >= MATCH_LIMIT) return;
        try {
            boolean hasCond = !text.isEmpty() || !id.isEmpty() || !desc.isEmpty() || !cls.isEmpty();
            boolean ok = hasCond;
            if (ok && !text.isEmpty()) {
                String t = str(n.getText());
                String c = str(n.getContentDescription());
                ok = contains ? (t.contains(text) || c.contains(text)) : (t.equals(text) || c.equals(text));
            }
            if (ok && !desc.isEmpty()) {
                String c = str(n.getContentDescription());
                ok = contains ? c.contains(desc) : c.equals(desc);
            }
            if (ok && !id.isEmpty()) {
                String rid = n.getViewIdResourceName();
                ok = rid != null && (contains ? rid.contains(id) : rid.equals(id));
            }
            if (ok && !cls.isEmpty()) {
                String l = str(n.getClassName());
                ok = contains ? l.contains(cls) : l.equals(cls);
            }
            if (ok) out.add(n);
            int cnt = n.getChildCount();
            for (int i = 0; i < cnt; i++) matchAll(n.getChild(i), text, id, desc, cls, contains, depth + 1, out);
        } catch (Throwable ignored) {
        }
    }

    // ======================= 按路径精确定位（同名元素不点错） =======================

    /**
     * 按 dump 给出的 path 精确定位：path 形如 "w0/2/5"，"w0" 是第 0 个窗口的 root，
     * 后面每段是该层子节点索引；兜底 dump 的根是 "a"。
     *
     * 为什么需要它：屏幕上一堆「确定」「更多」同名节点时，光靠 text 匹配只能得到「命中 N 个」，
     * 再按 index 猜——列表滚动、广告插入都会让 index 漂。path 是 UI 树里的绝对位置，最稳。
     * 代价：path 只在当次界面有效，界面一变就得重新 dump —— 所以支持附带校验条件，对不上就明确报错。
     */
    private static AccessibilityNodeInfo findByPath(KeepAlive s, String path) {
        if (path == null || path.isEmpty()) return null;
        try {
            String[] parts = path.split("/");
            AccessibilityNodeInfo cur;
            if (parts[0].startsWith("w")) {
                int wi = Integer.parseInt(parts[0].substring(1));
                List<AccessibilityWindowInfo> ws = s.getWindows();
                if (ws == null || wi < 0 || wi >= ws.size()) return null;
                cur = ws.get(wi).getRoot();
            } else {
                cur = s.getRootInActiveWindow();
            }
            for (int i = 1; i < parts.length && cur != null; i++) {
                int idx = Integer.parseInt(parts[i]);
                if (idx < 0 || idx >= cur.getChildCount()) return null;
                cur = cur.getChild(idx);
            }
            return cur;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** path 命中后，若 spec 还给了 text/id/desc/class 就当校验条件；不符返回原因，符合返回 null */
    private static String specMismatch(AccessibilityNodeInfo n, JSONObject spec) {
        String text = spec.optString("text", "");
        String id = spec.optString("id", "");
        String desc = spec.optString("desc", "");
        String cls = spec.optString("class", "");
        if (!text.isEmpty()) {
            String t = str(n.getText()), c = str(n.getContentDescription());
            if (!t.equals(text) && !c.equals(text)) return "的 text 不是「" + text + "」";
        }
        if (!desc.isEmpty() && !str(n.getContentDescription()).equals(desc)) {
            return "的 desc 不是「" + desc + "」";
        }
        if (!id.isEmpty() && !id.equals(str(n.getViewIdResourceName()))) {
            return "的 id 不是「" + id + "」";
        }
        if (!cls.isEmpty() && !cls.equals(str(n.getClassName()))) {
            return "的 class 不是「" + cls + "」";
        }
        return null;
    }

    // ======================= 线程封装：一律切主线程 =======================

    /** 后台线程入口：切主线程 dump 全量树，最多等 5 秒；超时或服务没连上返回 null */
    static JSONObject dumpUiBlocking() {
        final AtomicReference<JSONObject> box = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    box.set(dumpUi());
                } catch (Throwable ignored) {
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return box.get();
    }

    static JSONObject actBlocking(final String action, final JSONObject spec, final String arg) {
        final AtomicReference<JSONObject> box = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    box.set(act(action, spec == null ? new JSONObject() : spec, arg));
                } catch (Throwable ignored) {
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return box.get();
    }

    static JSONObject globalBlocking(final String name) {
        final AtomicReference<JSONObject> box = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    box.set(global(name));
                } catch (Throwable ignored) {
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return box.get();
    }

    /** 旧接口（screen.dump）：只留带文字的节点，保持老调用方不变 */
    static JSONArray dumpNodesBlocking() {
        JSONObject ui = dumpUiBlocking();
        if (ui == null) return null;
        JSONArray all = ui.optJSONArray("nodes");
        JSONArray out = new JSONArray();
        if (all == null) return out;
        for (int i = 0; i < all.length(); i++) {
            JSONObject n = all.optJSONObject(i);
            if (n == null) continue;
            boolean hasText = n.has("t") && !n.optString("t").isEmpty();
            boolean hasDesc = n.has("c") && !n.optString("c").isEmpty();
            if (hasText || hasDesc) out.put(n);
        }
        return out;
    }

    // ======================= 像素：无障碍自带截屏 =======================

    /**
     * 截屏（API 30+）。成功：{b64, w, h, quality, bytes}；失败：{err:"..."}。
     *
     * 为什么不用 MediaProjection：那玩意每次都要弹授权、进程被杀还得重来。
     * AccessibilityService.takeScreenshot() 只要无障碍服务开着就能用，没有弹窗。
     * 代价：需要 canTakeScreenshot 能力，且**装新包后必须去设置里把无障碍关掉再打开一次**才生效。
     */
    static JSONObject shotBlocking(final int quality, final int maxWidth) {
        JSONObject out = new JSONObject();
        try {
            KeepAlive s = INST;
            if (s == null) return out.put("err", "无障碍服务未连接（设置里 catphone 的无障碍开关）");
            if (Build.VERSION.SDK_INT < 30) {
                return out.put("err", "本机 Android " + Build.VERSION.RELEASE
                        + " 不支持无障碍截屏（需要 Android 11 / API 30 以上）");
            }
            AccessibilityServiceInfo si = s.getServiceInfo();
            if (si == null || (si.getCapabilities()
                    & AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) == 0) {
                return out.put("err", "无障碍服务没有截屏能力：装完新包后到「设置→无障碍→catphone」"
                        + "关掉再打开一次（系统只在服务重新绑定时重读 canTakeScreenshot），然后重试");
            }
            Shot30.grab(s, quality, maxWidth, out);
        } catch (Throwable t) {
            try {
                out.remove("err");
                out.put("err", "截屏失败：" + t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /**
     * 只被 SDK>=30 调用：takeScreenshot 及其相关类型都关在这里，
     * minSdk 24 的老机器永远走不到，不会触发类校验错误。
     */
    @android.annotation.TargetApi(30)
    private static final class Shot30 {

        static void grab(final KeepAlive s, final int quality, final int maxWidth,
                         final JSONObject out) throws Exception {
            final AtomicReference<Bitmap> got = new AtomicReference<>();
            final AtomicReference<String> fail = new AtomicReference<>();
            final CountDownLatch latch = new CountDownLatch(1);
            final Executor exec = new Executor() {
                @Override public void execute(Runnable r) {
                    new Thread(r, "catphone-shot").start();
                }
            };
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() {
                    try {
                        // 0 = Display.DEFAULT_DISPLAY
                        s.takeScreenshot(0, exec, new AccessibilityService.TakeScreenshotCallback() {
                            @Override public void onSuccess(AccessibilityService.ScreenshotResult res) {
                                try {
                                    HardwareBuffer hb = res.getHardwareBuffer();
                                    Bitmap hard = Bitmap.wrapHardwareBuffer(hb, res.getColorSpace());
                                    // HARDWARE 位图不能直接 compress，必须先 copy 成 ARGB_8888；
                                    // 拿到的 HardwareBuffer 要自己关（ScreenshotResult 没有 close()）
                                    Bitmap soft = hard == null ? null
                                            : hard.copy(Bitmap.Config.ARGB_8888, false);
                                    if (hard != null) hard.recycle();
                                    if (hb != null) hb.close();
                                    got.set(soft);
                                } catch (Throwable t) {
                                    fail.set("解出位图失败：" + t.getClass().getSimpleName()
                                            + ": " + t.getMessage());
                                } finally {
                                    latch.countDown();
                                }
                            }

                            @Override public void onFailure(int errorCode) {
                                fail.set("系统拒绝了截屏，errorCode=" + errorCode);
                                latch.countDown();
                            }
                        });
                    } catch (Throwable t) {
                        fail.set("调用 takeScreenshot 抛异常：" + t.getClass().getSimpleName()
                                + ": " + t.getMessage());
                        latch.countDown();
                    }
                }
            });
            if (!latch.await(8, TimeUnit.SECONDS)) {
                out.put("err", "截屏超时（8 秒）：无障碍可能被系统挂了，重开一次 App 再试");
                return;
            }
            if (fail.get() != null) {
                out.put("err", fail.get());
                return;
            }
            Bitmap bm = got.get();
            if (bm == null) {
                out.put("err", "截屏返回空位图");
                return;
            }
            try {
                int q = Math.max(1, Math.min(100, quality));
                Bitmap use = bm;
                Bitmap scaled = null;
                if (maxWidth > 0 && bm.getWidth() > maxWidth) {
                    int w = maxWidth;
                    int h = Math.max(1, Math.round(bm.getHeight() * (maxWidth / (float) bm.getWidth())));
                    scaled = Bitmap.createScaledBitmap(bm, w, h, true);
                    use = scaled;
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                boolean ok = use.compress(Bitmap.CompressFormat.JPEG, q, bos);
                int w = use.getWidth(), h = use.getHeight();
                if (scaled != null) scaled.recycle();
                if (!ok) {
                    out.put("err", "JPEG 压缩失败");
                    return;
                }
                out.put("b64", android.util.Base64.encodeToString(
                        bos.toByteArray(), android.util.Base64.NO_WRAP));
                out.put("w", w);
                out.put("h", h);
                out.put("quality", q);
                out.put("bytes", bos.size());
            } finally {
                bm.recycle();
            }
        }
    }

    // ======================= 手势：坐标级操作 =======================

    /**
     * 坐标手势（API 24+ dispatchGesture）。spec：
     *   {"type":"tap","x":..,"y":..,"ms":60}
     *   {"type":"swipe","x1":..,"y1":..,"x2":..,"y2":..,"ms":300}
     *   {"type":"pinch","cx":..,"cy":..,"scale":2.0,"ms":400,"radius":200}
     * 成功 {ok:true,type,ms}；失败 {ok:false,error:"..."}。
     *
     * 用途：界面上没有可点节点时（游戏、画布、自绘控件、WebView 局部）node 动作打不到，只能按坐标打。
     */
    static JSONObject gestureBlocking(final JSONObject spec) {
        final JSONObject r = new JSONObject();
        final KeepAlive s = INST;
        if (s == null) return putErr(r, "无障碍服务未连接（设置里 catphone 的无障碍开关）");
        if (spec == null) return putErr(r, "需要 spec");

        final String type = spec.optString("type", "");
        final int ms = Math.max(1, Math.min(10_000, spec.optInt("ms",
                "swipe".equals(type) || "pinch".equals(type) ? 300 : 60)));
        final android.util.DisplayMetrics dm = s.getResources().getDisplayMetrics();
        final int sw = Math.max(1, dm.widthPixels - 1);
        final int sh = Math.max(1, dm.heightPixels - 1);

        GestureDescription gd;
        try {
            GestureDescription.Builder b = new GestureDescription.Builder();
            if ("tap".equals(type) || "swipe".equals(type)) {
                Path p = new Path();
                if ("tap".equals(type)) {
                    float x = clamp(spec.optDouble("x", 0), 0, sw);
                    float y = clamp(spec.optDouble("y", 0), 0, sh);
                    p.moveTo(x, y);
                } else {
                    float x1 = clamp(spec.optDouble("x1", 0), 0, sw);
                    float y1 = clamp(spec.optDouble("y1", 0), 0, sh);
                    float x2 = clamp(spec.optDouble("x2", 0), 0, sw);
                    float y2 = clamp(spec.optDouble("y2", 0), 0, sh);
                    p.moveTo(x1, y1);
                    p.lineTo(x2, y2);
                }
                b.addStroke(new GestureDescription.StrokeDescription(p, 0, ms));
            } else if ("pinch".equals(type)) {
                float cx = clamp(spec.optDouble("cx", dm.widthPixels / 2.0), 0, sw);
                float cy = clamp(spec.optDouble("cy", dm.heightPixels / 2.0), 0, sh);
                double scale = spec.optDouble("scale", 2.0);
                if (scale <= 0) return putErr(r, "scale 必须 > 0（>1 张开 / <1 捏合）");
                float radius = (float) Math.max(1, spec.optDouble("radius", 200));
                // 两指沿 x 轴对开：scale>1 手指分开（放大），<1 靠拢（缩小）
                float leftFrom = clamp(cx - radius, 0, sw), rightFrom = clamp(cx + radius, 0, sw);
                float leftTo = clamp(cx - radius * scale, 0, sw), rightTo = clamp(cx + radius * scale, 0, sw);
                Path p1 = new Path();
                p1.moveTo(leftFrom, cy);
                p1.lineTo(leftTo, cy);
                Path p2 = new Path();
                p2.moveTo(rightFrom, cy);
                p2.lineTo(rightTo, cy);
                b.addStroke(new GestureDescription.StrokeDescription(p1, 0, ms));
                b.addStroke(new GestureDescription.StrokeDescription(p2, 0, ms));
            } else {
                return putErr(r, "不认识的 type：" + type + "（只支持 tap / swipe / pinch）");
            }
            gd = b.build();
        } catch (Throwable t) {
            return putErr(r, "构造手势失败：" + t.getClass().getSimpleName() + ": " + t.getMessage());
        }

        final GestureDescription gesture = gd;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> fail = new AtomicReference<>();
        final AtomicReference<Boolean> done = new AtomicReference<>(Boolean.FALSE);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    boolean dispatched = s.dispatchGesture(gesture,
                            new AccessibilityService.GestureResultCallback() {
                                @Override public void onCompleted(GestureDescription d) {
                                    done.set(Boolean.TRUE);
                                    latch.countDown();
                                }

                                @Override public void onCancelled(GestureDescription d) {
                                    fail.set("手势被系统取消（可能被其他触摸打断，或无障碍服务被限流）");
                                    latch.countDown();
                                }
                            }, null);
                    if (!dispatched) {
                        fail.set("dispatchGesture 返回 false：手势没被受理（坐标越界或服务刚断开）");
                        latch.countDown();
                    }
                } catch (Throwable t) {
                    fail.set("dispatchGesture 抛异常：" + t.getClass().getSimpleName()
                            + ": " + t.getMessage());
                    latch.countDown();
                }
            }
        });
        try {
            if (!latch.await(ms / 1000 + 5, TimeUnit.SECONDS)) {
                return putErr(r, "手势等结果超时");
            }
        } catch (InterruptedException ignored) {
        }
        if (fail.get() != null) return putErr(r, fail.get());
        try {
            r.put("ok", done.get() == Boolean.TRUE);
            r.put("type", type);
            r.put("ms", ms);
        } catch (Throwable ignored) {
        }
        return r;
    }

    private static JSONObject putErr(JSONObject r, String msg) {
        try {
            r.put("ok", false);
            r.put("error", msg);
        } catch (Throwable ignored) {
        }
        return r;
    }

    private static float clamp(double v, float lo, float hi) {
        if (Double.isNaN(v)) return lo;
        return (float) Math.max(lo, Math.min(hi, v));
    }

    // ======================= 小工具 =======================

    private static String str(CharSequence cs) {
        return cs == null ? "" : cs.toString();
    }

    private static JSONArray rectArr(Rect r) {
        return new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom);
    }

    private static JSONObject describe(AccessibilityNodeInfo n) throws Exception {
        JSONObject o = new JSONObject();
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        o.put("b", rectArr(b));
        String t = str(n.getText());
        if (!t.isEmpty()) o.put("t", t);
        String c = str(n.getContentDescription());
        if (!c.isEmpty()) o.put("c", c);
        String id = n.getViewIdResourceName();
        if (id != null && !id.isEmpty()) o.put("i", id);
        String cls = str(n.getClassName());
        if (!cls.isEmpty()) o.put("l", cls);
        o.put("clk", n.isClickable());
        o.put("edt", n.isEditable());
        return o;
    }

    private static String winType(int t) {
        if (t == AccessibilityWindowInfo.TYPE_APPLICATION) return "app";
        if (t == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return "ime";
        if (t == AccessibilityWindowInfo.TYPE_SYSTEM) return "system";
        if (t == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return "a11y_overlay";
        if (t == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER) return "split";
        return String.valueOf(t);
    }

    /** 系统设置里是否已为本 App 打开无障碍服务 */
    public static boolean enabled(Context c) {
        try {
            String flat = new ComponentName(c, KeepAlive.class).flattenToString();
            String shorter = c.getPackageName() + "/.KeepAlive";
            String on = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (on == null) return false;
            return on.contains(flat) || on.contains(shorter);
        } catch (Throwable t) {
            return false;
        }
    }
}
