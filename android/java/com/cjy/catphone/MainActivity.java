package com.cjy.catphone;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import com.google.android.material.timepicker.MaterialTimePicker;
import com.google.android.material.timepicker.TimeFormat;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 三页结构：主界面（状态总览）/ 通知（历史库）/ 设置（地址密钥 + 权限引导）。
 * 底部固定一条 tab 栏切换，页面靠 visibility 切换，不用 Fragment（省掉 AndroidX 依赖）。
 */
public class MainActivity extends androidx.appcompat.app.AppCompatActivity {

    static final String[] PERMS = {
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_AUDIO",
            // 故意不申请 POST_NOTIFICATIONS：没有通知权限时前台服务的通知不会渲染，
            // 但 isForeground 仍然成立（实测 Android 16），正好实现「常驻但不打扰」
            "android.permission.CAMERA",
            "android.permission.RECORD_AUDIO",
            "android.permission.READ_SMS",
            "android.permission.SEND_SMS",
            "android.permission.READ_CONTACTS",
            "android.permission.READ_CALL_LOG",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.READ_PHONE_STATE",
    };

    // 页面
    private FrameLayout content;
    private View pageMain, pageNoti, pageLock, pageSet;
    private Button[] tabs;

    // 主界面
    private TextView tvStatus, tvPerm, tvNotiStat;

    // 通知页
    private ListView lvNoti;
    private TextView tvNotiHead;
    private EditText etNotiQ;
    private android.widget.Spinner spNotiApp, spNotiTime;
    private android.widget.CheckBox cbNotiNoise;
    private final java.util.ArrayList<JSONObject> nItems = new java.util.ArrayList<>();
    private final java.util.ArrayList<String> nAppPkgs = new java.util.ArrayList<>();
    private final java.util.ArrayList<String> nAppNames = new java.util.ArrayList<>();
    private NotiAdapter nAdapter;
    private int nOffset = 0;
    private boolean nLoading = false;
    /** 加载中又被要求强制刷新（比如清理完历史）：等这轮结束再来一次，别把请求吃掉 */
    private boolean nReloadPending = false;
    private boolean nQuiet = false;
    private static final int PAGE = 200;
    private final android.util.LruCache<Long, android.graphics.Bitmap> nIcons =
            new android.util.LruCache<Long, android.graphics.Bitmap>(400) {
                @Override
                protected int sizeOf(Long k, android.graphics.Bitmap b) {
                    return 1;
                }
            };

    // 设置页
    private EditText etBase, etToken;

    // 通知页：入库过滤入口（规则管理走弹窗，不占页面空间）
    private MaterialButton btnFilter;

    @Override
    protected void onCreate(Bundle b) {
        // 主题必须在 super.onCreate 之前定下来，否则 Material 组件已经按旧主题建好了
        setTheme(Ui.light(this) ? R.style.AppTheme_Light : R.style.AppTheme);
        super.onCreate(b);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.bg(this));

        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        pageMain = buildMain();
        pageNoti = buildNoti();
        pageLock = buildLock();
        pageSet = buildSet();
        content.addView(pageMain);
        content.addView(pageNoti);
        content.addView(pageLock);
        content.addView(pageSet);

        root.addView(buildTabs());
        setContentView(root);

        show(0);

        if (getIntent() != null && getIntent().getBooleanExtra("autostart", false)) {
            saveAndStart();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && intent.getBooleanExtra("autostart", false)) saveAndStart();
    }

    @Override
    protected void onResume() {
        super.onResume();
        rebindNotiIfNeeded();
        autoRevokeNotiPermission();
        refreshMain();
        refreshLock();
        if (pageNoti.getVisibility() == View.VISIBLE) loadNoti();
        // 兜底：不管什么原因断了，只要用户把 App 打开就重新触发一次连接（幂等）
        if (!AgentService.status.startsWith("已连接")) {
            Intent i = new Intent(this, AgentService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        }
    }

    /**
     * 系统名单里已经有 catphone，但 listener 没被绑上 —— MIUI 上很常见（adb 写 settings、
     * 或者 App 被覆盖安装之后，系统不会自动重新绑定）。这种情况下主动 requestRebind，
     * 否则通知永远收不到、库里永远是 0 条。
     */
    private void rebindNotiIfNeeded() {
        try {
            if (!NotiListener.isEnabled(this) || NotiListener.CONNECTED) return;
            android.content.ComponentName cn =
                    new android.content.ComponentName(this, NotiListener.class);
            android.service.notification.NotificationListenerService.requestRebind(cn);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 把本 App 的通知权限自撤掉（Android 14+ 的 revokeSelfPermissionOnKill）。
     *
     * 为什么这么做：前台服务必须有通知对象，但**没有通知权限时系统不渲染那张卡片**，
     * 而 isForeground 依然为 true（实测 Android 16）—— 于是既保住前台级别，又彻底看不见。
     * 撤销会让进程在空闲时被杀一次，所以只在拿到权限的前提下做一次，用 prefs 标记防循环。
     */
    private void autoRevokeNotiPermission() {
        if (Build.VERSION.SDK_INT < 34) return;
        try {
            SharedPreferences sp = Prefs.get(this);
            if (sp.getBoolean("noti_revoked", false)) return;
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                sp.edit().putBoolean("noti_revoked", true).apply();   // 本来就没有，记一笔别再来
                return;
            }
            sp.edit().putBoolean("noti_revoked", true).apply();
            revokeSelfPermissionOnKill("android.permission.POST_NOTIFICATIONS");
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ 底栏

    private View buildTabs() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(Ui.barBg(this));
        bar.setPadding(0, dp(4), 0, dp(4));

        String[] names = {"主界面", "通知", "锁定", "设置"};
        tabs = new Button[names.length];
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            Button tb = new Button(this);
            tb.setText(names[i]);
            tb.setAllCaps(false);
            tb.setTextSize(13);
            tb.setBackgroundColor(Color.TRANSPARENT);
            tb.setOnClickListener(v -> show(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            bar.addView(tb, lp);
            tabs[i] = tb;
        }
        return bar;
    }

    private void show(int idx) {
        pageMain.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        pageNoti.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        pageLock.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        pageSet.setVisibility(idx == 3 ? View.VISIBLE : View.GONE);
        for (int i = 0; i < tabs.length; i++) {
            tabs[i].setTextColor(i == idx ? Ui.accent(this) : Ui.textSecondary(this));
        }
        if (idx == 0) refreshMain();
        if (idx == 2) refreshLock();
        if (idx == 1) {
            renderFilterEntry();
            loadApps();
            loadNoti(true);
        }
    }

    // ------------------------------------------------------------------ 主界面

    private View buildMain() {
        ScrollView sv = new ScrollView(this);
        LinearLayout p = pad();
        sv.addView(p);

        TextView title = new TextView(this);
        title.setText("catphone");
        title.setTextSize(26);
        title.setGravity(Gravity.CENTER);
        p.addView(title);

        tvStatus = new TextView(this);
        tvStatus.setTextSize(15);
        tvStatus.setPadding(0, dp(16), 0, dp(8));
        p.addView(tvStatus);

        tvPerm = new TextView(this);
        tvPerm.setTextSize(13);
        tvPerm.setPadding(0, 0, 0, dp(16));
        p.addView(tvPerm);

        tvNotiStat = new TextView(this);
        tvNotiStat.setTextSize(13);
        tvNotiStat.setPadding(0, 0, 0, dp(16));
        p.addView(tvNotiStat);

        p.addView(button("立即重连", v -> {
            Intent i = new Intent(this, AgentService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
            refreshMain();
        }));
        p.addView(button("刷新状态", v -> refreshMain()));

        TextView tip = new TextView(this);
        tip.setTextSize(11);
        tip.setTextColor(Ui.textSecondary(this));
        tip.setPadding(0, dp(16), 0, 0);
        tip.setText("App 主动连主机，主机不需要能反向连手机。断线会自动重试。");
        p.addView(tip);
        return sv;
    }

    private void refreshMain() {
        tvStatus.setText("服务：" + AgentService.status + "    v" + appVer());
        tvPerm.setText("全盘文件：" + (Environment.isExternalStorageManager() ? "已开" : "未开")
                + "\n通知使用权：" + (NotiListener.isEnabled(this) ? "已开" : "未开")
                + "\n悬浮窗：" + (Settings.canDrawOverlays(this) ? "已开" : "未开")
                + "\n设备管理器：" + (LockSched.adminActive(this) ? "已开" : "未开")
                + "\n无障碍（保活）：" + (KeepAlive.enabled(this) ? "已开" : "未开"));

        // 统计查库放后台，主线程不碰数据库
        new Thread(() -> {
            String txt;
            try {
                JSONObject st = NotifyDb.get(this).stats();
                txt = "通知历史：" + st.optInt("total") + " 条"
                        + (st.optString("last_time").isEmpty() ? ""
                        : "（最近 " + st.optString("last_time") + "）");
            } catch (Throwable t) {
                txt = "通知历史：读取失败";
            }
            final String out = txt;
            runOnUiThread(() -> tvNotiStat.setText(out));
        }, "catphone-stat").start();
    }

    // ------------------------------------------------------------------ 通知页

    private View buildNoti() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(10), dp(10), dp(10), 0);

        tvNotiHead = new TextView(this);
        tvNotiHead.setTextSize(12);
        tvNotiHead.setPadding(0, 0, 0, dp(6));
        p.addView(tvNotiHead);

        nQuiet = true;   // 构建期间别让 Spinner 的选中回调触发查询

        // 筛选一：应用 + 时间
        LinearLayout r1 = new LinearLayout(this);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        spNotiApp = new android.widget.Spinner(this);
        spNotiTime = new android.widget.Spinner(this);
        nAppNames.add("全部应用");
        nAppPkgs.add("");
        spNotiApp.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, nAppNames));
        spNotiTime.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[]{"全部时间", "今天", "近 7 天", "近 30 天"}));
        r1.addView(spNotiApp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.7f));
        r1.addView(spNotiTime, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        p.addView(r1);

        android.widget.AdapterView.OnItemSelectedListener sel =
                new android.widget.AdapterView.OnItemSelectedListener() {
                    @Override
                    public void onItemSelected(android.widget.AdapterView<?> parent, View view,
                                               int position, long id) {
                        if (!nQuiet) loadNoti(true);
                    }

                    @Override
                    public void onNothingSelected(android.widget.AdapterView<?> parent) {
                    }
                };
        spNotiApp.setOnItemSelectedListener(sel);
        spNotiTime.setOnItemSelectedListener(sel);

        // 筛选二：关键字
        LinearLayout r2 = new LinearLayout(this);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        etNotiQ = new EditText(this);
        etNotiQ.setHint("关键字（标题/正文/应用名）");
        etNotiQ.setTextSize(13);
        etNotiQ.setSingleLine(true);
        r2.addView(etNotiQ, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        r2.addView(button("搜索", v -> loadNoti(true)));
        p.addView(r2);

        // 筛选三：噪音 / 未读
        LinearLayout r3 = new LinearLayout(this);
        r3.setOrientation(LinearLayout.HORIZONTAL);
        cbNotiNoise = new android.widget.CheckBox(this);
        cbNotiNoise.setText("隐藏系统噪音");
        cbNotiNoise.setTextSize(12);
        cbNotiNoise.setOnCheckedChangeListener((b, c) -> loadNoti(true));
        r3.addView(cbNotiNoise, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnFilter = new MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        btnFilter.setAllCaps(false);
        btnFilter.setTextSize(11);
        btnFilter.setTextColor(Ui.accent(this));
        btnFilter.setStrokeColor(ColorStateList.valueOf(Ui.fieldStroke(this)));
        btnFilter.setCornerRadius(dp(9));
        btnFilter.setInsetTop(0);
        btnFilter.setInsetBottom(0);
        btnFilter.setMinHeight(0);
        btnFilter.setMinimumHeight(dp(30));
        btnFilter.setMinWidth(0);
        btnFilter.setMinimumWidth(dp(56));
        btnFilter.setPadding(dp(8), 0, dp(8), 0);
        btnFilter.setOnClickListener(v -> openRulesDialog());
        r3.addView(btnFilter);
        p.addView(r3);

        // 操作行
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.addView(button("刷新", v -> {
            loadApps();
            loadNoti(true);
        }), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(button("加载更多", v -> loadNoti(false)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // 「清空全库」已按用户要求移除：删数据只走「过滤 → 清理历史」（按规则、带二次确认）
        p.addView(bar);

        lvNoti = new ListView(this);
        nAdapter = new NotiAdapter();
        lvNoti.setAdapter(nAdapter);
        lvNoti.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < nItems.size()) showNotiDetail(nItems.get(position));
        });
        p.addView(lvNoti, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        nQuiet = false;
        return p;
    }

    /** 时间筛选 → since 毫秒（0 = 不限） */
    private long sinceForTime() {
        int i = spNotiTime == null ? 0 : spNotiTime.getSelectedItemPosition();
        long now = System.currentTimeMillis();
        switch (i) {
            case 1: {
                java.util.Calendar c = java.util.Calendar.getInstance();
                c.set(java.util.Calendar.HOUR_OF_DAY, 0);
                c.set(java.util.Calendar.MINUTE, 0);
                c.set(java.util.Calendar.SECOND, 0);
                c.set(java.util.Calendar.MILLISECOND, 0);
                return c.getTimeInMillis();
            }
            case 2:
                return now - 7L * 86400_000L;
            case 3:
                return now - 30L * 86400_000L;
            default:
                return 0;
        }
    }

    private void loadNoti() {
        loadNoti(true);
    }

    private void loadNoti(final boolean reset) {
        if (nLoading) {
            if (reset) nReloadPending = true;   // 别丢掉这次强制刷新
            return;
        }
        nLoading = true;
        if (reset) {
            nOffset = 0;
            tvNotiHead.setText("读取中…");
        }

        final JSONObject args = new JSONObject();
        try {
            int ap = spNotiApp == null ? 0 : spNotiApp.getSelectedItemPosition();
            if (ap > 0 && ap < nAppPkgs.size()) args.put("pkg", nAppPkgs.get(ap));
            long since = sinceForTime();
            if (since > 0) args.put("since", since);
            String q = etNotiQ == null ? "" : etNotiQ.getText().toString().trim();
            if (!q.isEmpty()) args.put("q", q);
            if (cbNotiNoise != null && cbNotiNoise.isChecked()) args.put("hide_noise", 1);
            args.put("limit", PAGE);
            args.put("offset", reset ? 0 : nOffset);
        } catch (Throwable ignored) {
        }

        new Thread(() -> {
            final java.util.ArrayList<JSONObject> list = new java.util.ArrayList<>();
            long total = 0;
            String err = null;
            try {
                JSONObject d = NotifyDb.get(this).query(args);
                total = d.optLong("total", 0);
                JSONArray arr = d.optJSONArray("items");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) list.add(arr.getJSONObject(i));
                }
            } catch (Throwable t) {
                err = String.valueOf(t);
            }
            final long tot = total;
            final String e = err;
            runOnUiThread(() -> {
                if (e != null) {
                    tvNotiHead.setText("读取失败：" + e);
                    nLoading = false;
                    if (nReloadPending) {
                        nReloadPending = false;
                        loadNoti(true);
                    }
                    return;
                }
                if (reset) nItems.clear();
                nItems.addAll(list);
                nOffset = nItems.size();
                nAdapter.notifyDataSetChanged();
                tvNotiHead.setText("共 " + tot + " 条，已显示 " + nItems.size() + " 条"
                        + (Filters.FILTERED > 0 ? "（本次已过滤 " + Filters.FILTERED + " 条）" : "")
                        + (nItems.isEmpty() ? "（没有记录——确认「通知使用权」已给 catphone）" : ""));
                nLoading = false;
                if (nReloadPending) {
                    nReloadPending = false;
                    loadNoti(true);
                }
            });
            preloadIcons(list);
        }, "catphone-noti").start();
    }

    /** 把这一页的图标从库里读进内存缓存，读完刷新一次列表 */
    private void preloadIcons(java.util.List<JSONObject> list) {
        boolean any = false;
        for (JSONObject o : list) {
            long id = o.optLong("id", 0);
            if (id <= 0 || nIcons.get(id) != null) continue;
            byte[] b = NotifyDb.get(this).iconBytes(id, false);
            if (b == null) b = NotifyDb.get(this).iconBytes(id, true);
            if (b == null) continue;
            android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length);
            if (bm == null) continue;
            nIcons.put(id, bm);
            any = true;
        }
        if (any) runOnUiThread(() -> nAdapter.notifyDataSetChanged());
    }

    /** 应用下拉：重建选项（尽量保留旧选择） */
    private void loadApps() {
        try {
            int keep = spNotiApp == null ? 0 : spNotiApp.getSelectedItemPosition();
            JSONArray arr = NotifyDb.get(this).apps();
            boolean wasQuiet = nQuiet;
            nQuiet = true;
            nAppNames.clear();
            nAppPkgs.clear();
            nAppNames.add("全部应用");
            nAppPkgs.add("");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String nm = o.optString("app");
                if (nm.isEmpty()) nm = o.optString("pkg");
                nAppNames.add(nm + " (" + o.optLong("n", 0) + ")");
                nAppPkgs.add(o.optString("pkg"));
            }
            if (spNotiApp != null) {
                spNotiApp.setAdapter(new ArrayAdapter<>(this,
                        android.R.layout.simple_spinner_dropdown_item, nAppNames));
                if (keep > 0 && keep < nAppNames.size()) spNotiApp.setSelection(keep);
            }
            nQuiet = wasQuiet;
        } catch (Throwable ignored) {
        }
    }

    /** 点按一条通知：先弹窗列出这条通知的全部信息，再由「跳转」按钮走原来的精确跳转 */
    private void showNotiDetail(JSONObject row) {
        if (row == null) return;
        final long id = row.optLong("id", 0);
        final JSONObject fallback = row;
        new Thread(() -> {
            JSONObject d = null;
            try {
                d = NotifyDb.get(this).detail(id);
            } catch (Throwable ignored) {
            }
            final JSONObject full = (d == null || d.length() == 0) ? fallback : d;
            runOnUiThread(() -> buildDetailDialog(full));
        }).start();
    }

    /** 详情字段的显示顺序与中文名；没列到的字段按原名附在最后 */
    private static final String[][] DETAIL_LABELS = {
            {"app", "应用"}, {"pkg", "包名"}, {"ts", "时间"}, {"when_ts", "通知时间戳"},
            {"title", "标题"}, {"text", "正文"}, {"big", "大文本"}, {"sub", "副标题"},
            {"text_lines", "多行文本"}, {"summary", "摘要"}, {"info", "信息"}, {"ticker", "滚动文字"},
            {"channel", "渠道"}, {"group_key", "分组"}, {"sort_key", "排序键"}, {"category", "分类"},
            {"priority", "优先级"}, {"visibility", "可见性"}, {"number", "号码"},
            {"ongoing", "常驻通知"}, {"clearable", "可清除"}, {"noise", "系统噪音"},
            {"nid", "系统通知id"}, {"tag", "tag"}, {"key", "key"}, {"id", "库内id"},
            {"actions", "按钮动作"}, {"intent_pkg", "跳转包名"}, {"sound", "声音"}, {"vibrate", "震动"},
            {"defaults", "默认值"}, {"flags", "flags"}, {"color", "颜色"},
            {"progress", "进度"}, {"progress_max", "进度上限"}, {"messages", "消息列表"},
            {"icon_small_name", "小图标名"}, {"icon_large_name", "大图标名"},
            {"extras_json", "附加字段"}, {"raw", "原始数据"}, {"read", "已读"}
    };

    private String fmtTs(long ms) {
        if (ms <= 0) return "";
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                java.util.Locale.CHINA).format(new java.util.Date(ms));
    }

    private void buildDetailDialog(JSONObject o) {
        final java.util.LinkedHashMap<String, String> shown = new java.util.LinkedHashMap<>();
        final java.util.HashSet<String> used = new java.util.HashSet<>();
        for (String[] pair : DETAIL_LABELS) {
            String k = pair[0];
            if (!o.has(k) || o.isNull(k)) continue;
            String v;
            if ("ts".equals(k) || "when_ts".equals(k)) {
                long t = o.optLong(k, 0);
                v = fmtTs(t) + (t > 0 ? "  (" + t + ")" : "");
            } else {
                v = String.valueOf(o.opt(k));
            }
            if (v.trim().isEmpty()) continue;
            if (v.length() > 8000) v = v.substring(0, 8000) + "…（共 " + v.length() + " 字，已截断）";
            shown.put(pair[1], v);
            used.add(k);
        }
        java.util.Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (used.contains(k)) continue;
            String v = String.valueOf(o.opt(k));
            if (v.trim().isEmpty()) continue;
            if (v.length() > 4000) v = v.substring(0, 4000) + "…（已截断）";
            shown.put(k, v);
        }

        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, String> e : shown.entrySet()) {
            sb.append("【").append(e.getKey()).append("】\n").append(e.getValue()).append("\n\n");
        }
        final String all = sb.toString().trim();

        TextView tv = new TextView(this);
        tv.setText(all);
        tv.setTextIsSelectable(true);
        tv.setTextColor(Ui.textBody(this));
        tv.setTextSize(12.5f);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setPadding(dp(18), dp(10), dp(14), dp(10));

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("通知详情")
                .setView(sv)
                .setPositiveButton("跳转", (d, w) -> jumpTo(o))
                .setNeutralButton("复制全部", (d, w) -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("noti", all));
                    android.widget.Toast.makeText(this, "已复制到剪贴板",
                            android.widget.Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /**
     * 点按跳转：库里的 raw 是整条 Notification 的 parcel，反序列化后能拿到
     * contentIntent（PendingIntent）→ send() 直达原页面（原 App 还活着时有效）。
     * 跳不到就明确报失败，不做「启动该 App」的兜底。
     */
    private void jumpTo(JSONObject o) {
        if (o == null) return;
        boolean ok = false;

        // 内存里还攥着这条通知的 PendingIntent → 精确跳回原页面
        android.app.PendingIntent cached = NotiListener.pendingFor(o.optString("key", ""));
        if (cached != null) {
            try {
                cached.send();
                ok = true;
            } catch (Throwable ignored) {
            }
        }

        if (!ok) {
            android.widget.Toast.makeText(this,
                    "无法精确跳转：这条通知的跳转凭证已失效（原 App 重启或 catphone 重启过）",
                    android.widget.Toast.LENGTH_LONG).show();
        }
    }

    /** 每行：图标 + 标题 + 应用·时间 + 正文；未读高亮，已读变灰 */
    private class NotiAdapter extends android.widget.BaseAdapter {
        @Override
        public int getCount() {
            return nItems.size();
        }

        @Override
        public Object getItem(int position) {
            return nItems.get(position);
        }

        @Override
        public long getItemId(int position) {
            return nItems.get(position).optLong("id", position);
        }

        @Override
        public View getView(int position, View convert, ViewGroup parent) {
            LinearLayout row;
            android.widget.ImageView iv;
            TextView tvTitle, tvMeta, tvBody;
            if (convert == null) {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(dp(8), dp(8), dp(8), dp(8));

                iv = new android.widget.ImageView(MainActivity.this);
                int side = dp(40);
                row.addView(iv, new LinearLayout.LayoutParams(side, side));

                LinearLayout col = new LinearLayout(MainActivity.this);
                col.setOrientation(LinearLayout.VERTICAL);
                col.setPadding(dp(10), 0, 0, 0);
                tvTitle = new TextView(MainActivity.this);
                tvTitle.setTextSize(14);
                tvTitle.setSingleLine(true);
                tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
                tvMeta = new TextView(MainActivity.this);
                tvMeta.setTextSize(11);
                tvMeta.setTextColor(Ui.textSecondary(MainActivity.this));
                tvBody = new TextView(MainActivity.this);
                tvBody.setTextSize(12);
                tvBody.setMaxLines(2);
                tvBody.setEllipsize(android.text.TextUtils.TruncateAt.END);
                col.addView(tvTitle);
                col.addView(tvMeta);
                col.addView(tvBody);
                row.addView(col, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                row.setTag(new View[]{iv, tvTitle, tvMeta, tvBody});
            } else {
                row = (LinearLayout) convert;
                View[] v = (View[]) row.getTag();
                iv = (android.widget.ImageView) v[0];
                tvTitle = (TextView) v[1];
                tvMeta = (TextView) v[2];
                tvBody = (TextView) v[3];
            }

            JSONObject o = nItems.get(position);
            android.graphics.Bitmap bm = nIcons.get(o.optLong("id", 0));
            if (bm != null) iv.setImageBitmap(bm);
            else iv.setImageResource(android.R.drawable.ic_popup_reminder);

            String app = o.optString("app");
            if (app.isEmpty()) app = o.optString("pkg");
            String title = o.optString("title");
            if (title.isEmpty()) title = app;
            String body = o.optString("text");
            if (body.isEmpty()) body = o.optString("big");
            if (body.isEmpty()) body = o.optString("sub");

            tvTitle.setText(title);
            tvMeta.setText(app + " · " + o.optString("time")
                    + (o.optInt("noise", 0) == 1 ? " · 系统噪音" : ""));
            tvBody.setText(body);

            tvTitle.setTextColor(Ui.textPrimary(MainActivity.this));
            tvBody.setTextColor(Ui.textBody(MainActivity.this));
            return row;
        }
    }

    // ------------------------------------------------------------------ 通知入库过滤（结构化编辑）

    /** 通知页里的「过滤」入口按钮文字（不占页面空间，点开才管理规则） */
    private void renderFilterEntry() {
        if (btnFilter == null) return;
        int n = Filters.list(this).size();
        btnFilter.setText(n == 0 ? "过滤：未设" : "过滤 " + n + " 条");
    }

    /** 规则管理：一个小弹窗，列表 + 新建。不进页面布局，不挤占通知列表空间。 */
    private void openRulesDialog() {
        final androidx.appcompat.app.AlertDialog[] holder = new androidx.appcompat.app.AlertDialog[1];
        final Runnable[] reopen = new Runnable[1];
        reopen[0] = () -> {
            if (holder[0] != null) holder[0].dismiss();
            openRulesDialog();
        };

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(6), dp(20), dp(4));

        java.util.List<Filters.Rule> rs = Filters.list(this);
        TextView sum = new TextView(this);
        String head = rs.isEmpty() ? "还没有规则 —— 所有通知都会入库"
                : "命中规则的不会入库；点一条可改，✕ 删除";
        if (Filters.FILTERED > 0) head += " · 本次已拦 " + Filters.FILTERED + " 条";
        sum.setText(head);
        sum.setTextSize(11.5f);
        sum.setTextColor(Ui.textSecondary(this));
        sum.setPadding(0, 0, 0, dp(10));
        box.addView(sum);

        ScrollView sv = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        if (rs.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("点下面「＋ 新建规则」加第一条，比如某个应用里反复刷屏的短通知。");
            empty.setTextSize(11.5f);
            empty.setTextColor(Ui.textFaint(this));
            empty.setPadding(dp(4), dp(4), dp(4), dp(8));
            list.addView(empty);
        } else {
            for (Filters.Rule r : rs) list.addView(ruleRow(r, reopen[0]));
        }
        sv.addView(list);
        box.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300)));

        MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(this)
                .setTitle("入库过滤规则")
                .setView(box)
                .setNegativeButton("关闭", null)
                .setNeutralButton("清理历史", null)
                .setPositiveButton("＋ 新建规则", null);
        final androidx.appcompat.app.AlertDialog dlg = b.create();
        holder[0] = dlg;
        dlg.setOnShowListener(x -> {
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(v -> {
                        dlg.dismiss();
                        openRuleDialog(null, reopen[0]);
                    });
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)
                    .setOnClickListener(v -> {
                        dlg.dismiss();
                        confirmPurge(reopen[0]);
                    });
        });
        dlg.setOnDismissListener(d -> renderFilterEntry());
        dlg.show();
    }

    private void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    /** 按当前规则清理库里已有记录：先统计 → 二次确认 → 才删 */
    private void confirmPurge(final Runnable refresh) {
        final java.util.List<Filters.Rule> rules = Filters.list(this);
        if (rules.isEmpty()) {
            toast("还没有规则，先建一条");
            return;
        }
        new Thread(() -> {
            final int n = NotifyDb.get(this).countByRules(this, rules);
            runOnUiThread(() -> {
                if (n < 0) {
                    toast("统计失败");
                    return;
                }
                if (n == 0) {
                    toast("库里的记录没有命中当前规则，不用清理");
                    return;
                }
                new MaterialAlertDialogBuilder(this)
                        .setTitle("按规则清理历史")
                        .setMessage("库里已有 " + n + " 条命中当前 " + rules.size()
                                + " 条规则的通知。\n删除后不可恢复（不影响今后的入库过滤）。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("删除这 " + n + " 条", (d, w) -> new Thread(() -> {
                            final int del = NotifyDb.get(this).purgeByRules(this, rules);
                            runOnUiThread(() -> {
                                toast(del < 0 ? "清理失败" : "已删除 " + del + " 条");
                                // 删完三样都要重来：应用下拉的计数、列表、过滤入口上的条数
                                loadApps();
                                loadNoti(true);
                                renderFilterEntry();
                                if (refresh != null) refresh.run();
                            });
                        }).start())
                        .show();
            });
        }).start();
    }

    private View ruleRow(final Filters.Rule r, final Runnable onChanged) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(roundBg(Ui.rowBg(this), 10));
        row.setPadding(dp(12), dp(10), dp(4), dp(10));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(6);
        row.setLayoutParams(rlp);

        TextView tv = new TextView(this);
        tv.setText(r.sentence());
        tv.setTextSize(12.5f);
        tv.setTextColor(r.enabled ? Ui.textPrimary(this) : Ui.textFaint(this));
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView del = new TextView(this);
        del.setText("✕");
        del.setTextSize(15);
        del.setTextColor(Ui.textFaint(this));
        del.setPadding(dp(14), dp(2), dp(12), dp(2));
        del.setOnClickListener(v -> {
            Filters.remove(this, r);
            renderFilterEntry();
            if (onChanged != null) onChanged.run();
        });
        row.addView(del);

        row.setOnClickListener(v -> openRuleDialog(r, onChanged));
        return row;
    }

    private android.graphics.drawable.GradientDrawable roundBg(int color, int radiusDp) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private TextView fieldLabel(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(11);
        t.setTextColor(Ui.textSecondary(this));
        t.setPadding(dp(2), dp(10), 0, dp(2));
        return t;
    }

    private TextInputLayout outlinedField(String hint) {
        TextInputLayout til = new TextInputLayout(this);
        til.setHint(hint);
        til.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        til.setBoxStrokeColor(Ui.fieldStroke(this));
        til.setHintTextColor(ColorStateList.valueOf(Ui.textFaint(this)));
        return til;
    }

    /** 表单式新建/编辑规则。editing == null 表示新建。 */
    private void copyCond(Filters.Cond from, Filters.Cond to) {
        to.field = from.field;
        to.mode = from.mode;
        to.text = from.text;
        to.lenOp = from.lenOp;
        to.len = from.len;
        to.lenField = from.lenField;
    }

    /** 一个条件块（标题 / 正文）：留空 = 不限定；改任何控件都回写进 out */
    private View condBlock(String label, final Filters.Cond out, final Runnable onChanged) {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.addView(fieldLabel(label));

        final android.widget.Spinner spMode = new android.widget.Spinner(this);
        spMode.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"包含文本", "正则表达式"}));
        spMode.setSelection("regex".equals(out.mode) ? 1 : 0);

        final TextInputLayout til = outlinedField("匹配内容（留空 = 不限定）");
        final TextInputEditText et = new TextInputEditText(this);
        et.setTextSize(13);
        et.setSingleLine(true);
        et.setText(out.text);
        til.addView(et);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        final android.widget.Spinner spLen = new android.widget.Spinner(this);
        spLen.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"长度不限", "≤ 小于等于", "≥ 大于等于", "＝ 等于"}));
        spLen.setSelection(Math.max(0, Math.min(3, out.lenOp)));
        row.addView(spLen, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f));
        final TextInputLayout tilLen = outlinedField("字数");
        final TextInputEditText etLen = new TextInputEditText(this);
        etLen.setTextSize(13);
        etLen.setSingleLine(true);
        etLen.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (out.len > 0) etLen.setText(String.valueOf(out.len));
        tilLen.addView(etLen);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(10);
        row.addView(tilLen, lp);

        v.addView(spMode);
        v.addView(til);
        v.addView(row);

        final Runnable sync = () -> {
            out.mode = spMode.getSelectedItemPosition() == 1 ? "regex" : "contains";
            out.text = et.getText().toString().trim();
            out.lenOp = spLen.getSelectedItemPosition();
            try {
                out.len = Integer.parseInt(etLen.getText().toString().trim());
            } catch (Throwable t) {
                out.len = 0;
            }
            // 正则写错当场标出来，别等点保存
            if ("regex".equals(out.mode) && !out.text.isEmpty()) {
                try {
                    java.util.regex.Pattern.compile(out.text);
                    til.setError(null);
                } catch (Throwable t) {
                    til.setError("正则写错了：" + t.getMessage());
                }
            } else {
                til.setError(null);
            }
            if (onChanged != null) onChanged.run();
        };

        android.text.TextWatcher w = new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }

            public void onTextChanged(CharSequence s, int a, int b, int c) { }

            public void afterTextChanged(android.text.Editable s) {
                sync.run();
            }
        };
        et.addTextChangedListener(w);
        etLen.addTextChangedListener(w);
        android.widget.AdapterView.OnItemSelectedListener sel =
                new android.widget.AdapterView.OnItemSelectedListener() {
                    public void onItemSelected(android.widget.AdapterView<?> p1, View v2, int i, long id) {
                        sync.run();
                    }

                    public void onNothingSelected(android.widget.AdapterView<?> p1) {
                    }
                };
        spMode.setOnItemSelectedListener(sel);
        spLen.setOnItemSelectedListener(sel);
        return v;
    }

    /** 表单式新建/编辑规则：应用 + 标题条件 + 正文条件（各条件可留空） */
    private void openRuleDialog(final Filters.Rule editing, final Runnable afterSave) {
        final java.util.ArrayList<String> labels = new java.util.ArrayList<>();
        final java.util.ArrayList<String> pkgs = new java.util.ArrayList<>();
        try {
            JSONArray arr = NotifyDb.get(this).apps();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String nm = o.optString("app");
                String pk = o.optString("pkg");
                labels.add(nm.isEmpty() ? pk : nm);
                pkgs.add(pk);
            }
        } catch (Throwable ignored) {
        }

        final Filters.Cond tc = new Filters.Cond("title");
        final Filters.Cond bc = new Filters.Cond("text");
        if (editing != null) {
            for (Filters.Cond c : editing.conds) {
                if (c.isEmpty()) continue;
                if ("text".equals(c.field)) copyCond(c, bc);
                else copyCond(c, tc);      // title 或旧格式的 any，都落到标题侧
            }
        }

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(2), dp(20), dp(2));

        box.addView(fieldLabel("应用"));
        TextInputLayout tilApp = outlinedField("选一个，或直接输包名 / 名称");
        final MaterialAutoCompleteTextView acApp = new MaterialAutoCompleteTextView(this);
        acApp.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        acApp.setTextSize(13);
        acApp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, labels));
        acApp.setThreshold(1);
        tilApp.addView(acApp);
        box.addView(tilApp);

        final Runnable[] upd = new Runnable[1];
        box.addView(condBlock("标题条件", tc, () -> {
            if (upd[0] != null) upd[0].run();
        }));
        box.addView(condBlock("正文条件", bc, () -> {
            if (upd[0] != null) upd[0].run();
        }));

        final TextView preview = new TextView(this);
        preview.setTextSize(11.5f);
        preview.setTextColor(Ui.accent(this));
        preview.setPadding(dp(2), dp(14), dp(2), dp(2));
        box.addView(preview);

        upd[0] = () -> {
            Filters.Rule r = new Filters.Rule();
            String a = acApp.getText().toString().trim();
            int idx = labels.indexOf(a);
            r.app = idx >= 0 ? pkgs.get(idx) : a;
            r.name = idx >= 0 ? labels.get(idx) : "";
            if (!tc.isEmpty()) r.conds.add(tc);
            if (!bc.isEmpty()) r.conds.add(bc);
            preview.setText("效果：" + r.sentence() + " → 不记录");
        };

        acApp.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }

            public void onTextChanged(CharSequence s, int a, int b, int c) { }

            public void afterTextChanged(android.text.Editable s) {
                upd[0].run();
            }
        });
        if (editing != null) acApp.setText(editing.name.isEmpty() ? editing.app : editing.name);
        upd[0].run();

        MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(this)
                .setTitle(editing == null ? "新建过滤规则" : "编辑过滤规则")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null);
        if (editing != null) {
            b.setNeutralButton("删除", (d, w) -> {
                Filters.remove(this, editing);
                renderFilterEntry();
                if (afterSave != null) afterSave.run();
            });
        }
        final androidx.appcompat.app.AlertDialog dlg = b.create();
        dlg.setOnShowListener(x -> dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String a = acApp.getText().toString().trim();
                    if (a.isEmpty()) {
                        tilApp.setError("先选或输入一个应用");
                        return;
                    }
                    tilApp.setError(null);
                    Filters.Rule r = new Filters.Rule();
                    int idx = labels.indexOf(a);
                    r.app = idx >= 0 ? pkgs.get(idx) : a;
                    r.name = idx >= 0 ? labels.get(idx) : "";
                    if (!tc.isEmpty()) r.conds.add(tc);
                    if (!bc.isEmpty()) r.conds.add(bc);
                    for (Filters.Cond c : r.conds) {
                        if (c.lenOp != 0 && c.len <= 0) {
                            toast("长度要填正整数");
                            return;
                        }
                        if ("regex".equals(c.mode) && !c.text.isEmpty()) {
                            try {
                                java.util.regex.Pattern.compile(c.text);
                            } catch (Throwable t) {
                                toast("正则写错了：" + t.getMessage());
                                return;
                            }
                        }
                    }
                    if (editing == null) Filters.add(this, r);
                    else Filters.update(this, editing, r);
                    renderFilterEntry();
                    if (afterSave != null) afterSave.run();
                    dlg.dismiss();
                }));
        dlg.show();
    }


    // ------------------------------------------------------------------ 设置页

    private View buildSet() {
        ScrollView sv = new ScrollView(this);
        LinearLayout p = pad();
        sv.addView(p);

        SharedPreferences sp = Prefs.get(this);

        p.addView(label("主机地址（校网 IP，https）"));
        etBase = new EditText(this);
        etBase.setText(sp.getString("base", "https://<主机IP>:7788"));
        etBase.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        p.addView(etBase);

        p.addView(label("连接密钥（token）"));
        etToken = new EditText(this);
        etToken.setText(sp.getString("token", ""));
        etToken.setInputType(InputType.TYPE_CLASS_TEXT);
        p.addView(etToken);

        p.addView(button("保存并连接", v -> saveAndStart()));
        p.addView(button("1. 申请运行时权限（相机/录音/短信/存储/通知…）",
                v -> requestPermissions(PERMS, 1001)));
        p.addView(button("2. 开启「所有文件访问」权限", v -> openAllFiles()));
        p.addView(button("3. 开启「通知使用权」（记录通知必须）", v -> openNotiAccess()));
        p.addView(button("4. 允许「显示在其他应用上层」（后台拍照/录音必须）", v -> openOverlay()));
        p.addView(button("5. 设为「无限制」省电策略（灭屏不断线，MIUI 必做）", v -> openPowerSettings()));
        p.addView(button("6. 隐藏通知栏图标（关掉本 App 通知，不影响连接）", v -> openNotiToggle()));
        p.addView(button("7. 开启「无障碍服务」（保活：划掉 App 后能自己回来）", v -> openAccessibility()));

        // ---- 外观：深色 / 亮色 ----
        p.addView(label("外观"));
        LinearLayout themeRow = new LinearLayout(this);
        themeRow.setOrientation(LinearLayout.HORIZONTAL);
        themeRow.addView(segmented("深色", !Ui.light(this), v -> {
            Ui.setLight(this, false);
            recreate();
        }), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(10);
        themeRow.addView(segmented("亮色", Ui.light(this), v -> {
            Ui.setLight(this, true);
            recreate();
        }), tlp);
        p.addView(themeRow);
        p.addView(button("停止服务", v -> {
            stopService(new Intent(this, AgentService.class));
            refreshMain();
        }));
        return sv;
    }

    void saveAndStart() {
        SharedPreferences.Editor e = Prefs.get(this).edit();
        e.putString("base", etBase.getText().toString().trim().replaceAll("/+$", ""));
        e.putString("token", etToken.getText().toString().trim());
        e.apply();
        Intent i = new Intent(this, AgentService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
        tvStatus.setText("服务：已启动，正在连接…");
    }

    // ------------------------------------------------------------------ 锁定页

    private TextView tvLockAdmin, tvLockState, tvLockLast;
    private MaterialButton btnLockAdmin, btnLockToggle;
    private LinearLayout lockWinList;

    private View buildLock() {
        ScrollView sv = new ScrollView(this);
        LinearLayout p = pad();
        sv.addView(p);

        TextView title = new TextView(this);
        title.setText("定时锁定");
        title.setTextSize(20);
        title.setTextColor(Ui.textPrimary(this));
        p.addView(title);

        TextView sub = new TextView(this);
        sub.setTextSize(11.5f);
        sub.setTextColor(Ui.textSecondary(this));
        sub.setPadding(0, dp(6), 0, dp(14));
        sub.setText("时段内每隔几秒查一次，手机没锁就锁上。跨天时段直接选（如 23:00 → 07:00）；"
                + "开始和结束选成同一时刻表示全天。灭着屏不算需要锁，解锁亮屏会立刻查一次。");
        p.addView(sub);

        // ---- 状态卡 ----
        MaterialCardView card = new MaterialCardView(this);
        card.setRadius(dp(14));
        card.setCardBackgroundColor(Ui.surface(this));
        card.setStrokeColor(Ui.stroke(this));
        card.setStrokeWidth(dp(1));
        card.setCardElevation(0);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(10), dp(14), dp(10));
        tvLockAdmin = statusRow(box);
        tvLockState = statusRow(box);
        tvLockLast = statusRow(box);
        card.addView(box);
        p.addView(card);

        // ---- 设备管理器授权 ----
        btnLockAdmin = outlined("授予设备管理器权限（不授权就锁不了）", v -> openDeviceAdmin());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(12);
        p.addView(btnLockAdmin, blp);

        // ---- 时段列表（可多段，各自可跨天；点行编辑，✕ 删除）----
        p.addView(label("锁定时段（可以加多段，任一段命中就锁）"));
        lockWinList = new LinearLayout(this);
        lockWinList.setOrientation(LinearLayout.VERTICAL);
        p.addView(lockWinList);
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        addLp.topMargin = dp(8);
        p.addView(outlined("＋ 新增时段", v -> editWindow(-1)), addLp);

        // ---- 启用开关 + 立即检查 ----
        LinearLayout actRow = new LinearLayout(this);
        actRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.35f);
        alp.topMargin = dp(14);
        btnLockToggle = outlined("定时锁", v -> {
            boolean was = LockSched.enabled(this);
            setLockEnabled(!was);
            refreshLock();
            toast(was ? "已停用定时锁" : "已启用定时锁");
        });
        actRow.addView(btnLockToggle, alp);
        LinearLayout.LayoutParams alp2 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        alp2.topMargin = dp(14);
        alp2.leftMargin = dp(10);
        actRow.addView(outlined("立即检查一次", v -> {
            String r = LockSched.tryLock(this);
            refreshLock();
            toast(r != null ? r : "这次没动作：" + LockSched.lastMsg(this));
        }), alp2);
        p.addView(actRow);

        TextView tip = new TextView(this);
        tip.setTextSize(11);
        tip.setTextColor(Ui.textFaint(this));
        tip.setPadding(0, dp(14), 0, 0);
        tip.setText("锁定靠设备管理器的「锁屏」能力，只申请这一项：不设密码、不清数据、不改锁屏。"
                + "\n检查任务挂在常驻前台服务上，所以「省电策略=无限制」那条也要设好，否则进程被冻结时不会到点锁。"
                + "\n授权设备管理器后，要卸载本 App 得先在设置里取消激活。");
        p.addView(tip);
        return sv;
    }

    private TextView statusRow(LinearLayout parent) {
        TextView t = new TextView(this);
        t.setTextSize(12.5f);
        t.setTextColor(Ui.textBody(this));
        t.setPadding(0, dp(3), 0, dp(3));
        parent.addView(t);
        return t;
    }

    /** 描边按钮（表单里的次级动作） */
    private MaterialButton outlined(String s, View.OnClickListener l) {
        MaterialButton b = new MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setCornerRadius(dp(10));
        b.setInsetTop(0);
        b.setInsetBottom(0);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(38));
        b.setTextColor(Ui.textBody(this));
        b.setStrokeColor(ColorStateList.valueOf(Ui.fieldStroke(this)));
        b.setOnClickListener(l);
        return b;
    }

    /** 24 小时制时间选择：跨天时段不用额外开关，选 23:00 → 07:00 就是跨天 */
    private void pickTimeInto(final int[] sel, final int which, final Runnable[] after) {
        MaterialTimePicker picker = new MaterialTimePicker.Builder()
                .setTimeFormat(TimeFormat.CLOCK_24H)
                .setHour(sel[which] / 60)
                .setMinute(sel[which] % 60)
                .setTitleText(which == 0 ? "时段 · 开始" : "时段 · 结束")
                .build();
        picker.addOnPositiveButtonClickListener(v -> {
            sel[which] = picker.getHour() * 60 + picker.getMinute();
            if (after != null && after[0] != null) after[0].run();
        });
        picker.show(getSupportFragmentManager(), "lock_time_" + which);
    }

    /** 时段列表：每行一句「23:00 → 07:00（跨天）」，点行编辑、✕ 删除 */
    private void renderWindows() {
        if (lockWinList == null) return;
        lockWinList.removeAllViews();
        final java.util.List<LockSched.Win> ws = LockSched.windows(this);
        if (ws.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有时段 —— 空着就不会锁");
            empty.setTextSize(12);
            empty.setTextColor(Ui.textFaint(this));
            empty.setPadding(dp(2), dp(6), 0, dp(6));
            lockWinList.addView(empty);
            return;
        }
        for (int i = 0; i < ws.size(); i++) {
            final int idx = i;
            final LockSched.Win w = ws.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(roundBg(Ui.rowBg(this), 10));
            row.setPadding(dp(12), dp(4), dp(6), dp(4));
            row.setClickable(true);
            row.setOnClickListener(v -> editWindow(idx));

            TextView tv = new TextView(this);
            tv.setText(w.text());
            tv.setTextSize(13);
            tv.setTextColor(Ui.textBody(this));
            row.addView(tv, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            MaterialButton del = outlined("✕", v -> {
                java.util.List<LockSched.Win> list = LockSched.windows(this);
                if (idx < list.size()) {
                    list.remove(idx);
                    LockSched.save(this, LockSched.enabled(this), list);
                    kickLockService();
                    refreshLock();
                }
            });
            del.setMinimumHeight(dp(30));
            del.setTextSize(12);
            row.addView(del, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(6);
            lockWinList.addView(row, rlp);
        }
    }

    /** 编辑（index>=0）或新增（index<0）一个时段 */
    private void editWindow(final int index) {
        final java.util.List<LockSched.Win> list = LockSched.windows(this);
        final LockSched.Win cur = (index >= 0 && index < list.size())
                ? list.get(index) : new LockSched.Win(23 * 60, 7 * 60, LockSched.DEFAULT_INTERVAL);
        final int[] sel = {cur.start, cur.end, cur.interval};

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), 0);

        final TextView preview = new TextView(this);
        preview.setTextSize(13);
        preview.setTextColor(Ui.accent(this));
        preview.setPadding(0, 0, 0, dp(12));
        box.addView(preview);

        final MaterialButton[] bb = new MaterialButton[2];
        final Runnable[] sync = new Runnable[1];
        bb[0] = outlined("开始", v -> pickTimeInto(sel, 0, sync));
        bb[1] = outlined("结束", v -> pickTimeInto(sel, 1, sync));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(bb[0], new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(10);
        row.addView(bb[1], tlp);
        box.addView(row);

        // 这一段自己的检查间隔（每段独立，不再是全局设置）
        final TextInputLayout tilGap = outlinedField("这段的检查间隔：多少秒查一次（至少 5 秒）");
        final TextInputEditText etGap = new TextInputEditText(this);
        etGap.setInputType(InputType.TYPE_CLASS_NUMBER);
        etGap.setTextSize(13);
        etGap.setSingleLine(true);
        etGap.setText(String.valueOf(sel[2]));
        tilGap.addView(etGap);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.topMargin = dp(12);
        box.addView(tilGap, glp);

        sync[0] = () -> {
            preview.setText("这一段：" + new LockSched.Win(sel[0], sel[1], sel[2]).text());
            bb[0].setText("开始 " + LockSched.fmt(sel[0]));
            bb[1].setText("结束 " + LockSched.fmt(sel[1]));
        };
        sync[0].run();

        MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(this)
                .setTitle(index >= 0 ? "编辑时段" : "新增时段")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null);
        AlertDialog dlg = b.create();
        dlg.setOnShowListener(x -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    int iv;
                    try {
                        iv = Integer.parseInt(etGap.getText().toString().trim());
                    } catch (Throwable t) {
                        iv = -1;
                    }
                    if (iv < LockSched.MIN_INTERVAL) {
                        tilGap.setError("至少 " + LockSched.MIN_INTERVAL + " 秒");
                        return;
                    }
                    tilGap.setError(null);
                    sel[2] = iv;
                    java.util.List<LockSched.Win> now = LockSched.windows(this);
                    LockSched.Win nw = new LockSched.Win(sel[0], sel[1], iv);
                    if (index >= 0 && index < now.size()) now.set(index, nw);
                    else now.add(nw);
                    LockSched.save(this, LockSched.enabled(this), now);
                    kickLockService();
                    dlg.dismiss();
                    refreshLock();
                }));
        dlg.show();
    }

    /** 只改启用状态并让服务立刻重排节拍（时段/间隔由每段的编辑弹窗自己保存） */
    private void setLockEnabled(boolean enabled) {
        LockSched.save(this, enabled, LockSched.windows(this));
        kickLockService();
    }

    /** 设置改了立刻让常驻服务重新算节拍，别干等上一轮排好的 sleep */
    private void kickLockService() {
        try {
            Intent i = new Intent(this, AgentService.class);
            i.setAction("lock_kick");
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) {
        }
    }

    private void refreshLock() {
        if (tvLockAdmin == null) return;

        boolean admin = LockSched.adminActive(this);
        tvLockAdmin.setText("设备管理器：" + (admin ? "已授权，可以锁屏" : "未授权 —— 不授权锁不了"));
        tvLockAdmin.setTextColor(admin ? Ui.textBody(this) : Ui.accent(this));
        btnLockAdmin.setVisibility(admin ? View.GONE : View.VISIBLE);

        renderWindows();

        boolean en = LockSched.enabled(this);
        tvLockState.setText("定时锁：" + LockSched.statusLine(this));
        tvLockState.setTextColor(en ? Ui.textBody(this) : Ui.textSecondary(this));

        long at = LockSched.lastAt(this);
        String msg = LockSched.lastMsg(this);
        tvLockLast.setText(at == 0 ? "上次检查：还没查过"
                : "上次检查：" + new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date(at)) + " · " + (msg.isEmpty() ? "—" : msg));

        if (en) {
            btnLockToggle.setText("定时锁：已启用 · 点这里停用");
            btnLockToggle.setBackgroundTintList(ColorStateList.valueOf(Ui.accent(this)));
            btnLockToggle.setTextColor(Ui.onAccent(this));
        } else {
            btnLockToggle.setText("定时锁：已停用 · 点这里启用");
            btnLockToggle.setBackgroundTintList(ColorStateList.valueOf(Color.TRANSPARENT));
            btnLockToggle.setTextColor(Ui.textBody(this));
        }

    }

    /** 打开系统「激活设备管理器」页（只勾了锁屏一项能力） */
    void openDeviceAdmin() {
        try {
            Intent i = new Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
            i.putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                    LockSched.cn(this));
            i.putExtra(android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "只申请「锁屏」一项能力：到了设定时段，手机没锁就自动锁上。"
                            + "不设密码、不清数据、不改锁屏方式。");
            startActivity(i);
        } catch (Throwable t) {
            toast("打不开设备管理器设置：" + t);
        }
    }

    // ------------------------------------------------------------------ 权限跳转

    void openAllFiles() {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ex) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        }
    }

    /** 无障碍服务是用来保活的，开关在系统设置里，App 不能自己开 */
    void openAccessibility() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Exception ex) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    void openNotiAccess() {
        try {
            startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
        } catch (Exception ex) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    void openOverlay() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception ex) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    /**
     * MIUI 的省电策略是灭屏断线的唯一原因（adb 层面改不动，系统白名单也压不住）。
     * 先试小米自己的省电页，没有就退回应用详情页 —— 那里也有「省电策略」入口。
     */
    void openPowerSettings() {
        try {
            Intent i = new Intent();
            i.setComponent(new android.content.ComponentName("com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"));
            i.putExtra("package_name", getPackageName());
            i.putExtra("package_label", "catphone");
            startActivity(i);
            return;
        } catch (Exception ignored) {
        }
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception ex) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    /**
     * 关掉本 App 的通知权限 = 通知栏彻底看不到 catphone。
     * 实测 Android 16 上关掉之后 isForeground 仍为 true、连接照跑。
     */
    void openNotiToggle() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ex) {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            }
        }
    }

    // ------------------------------------------------------------------ 小工具

    private LinearLayout pad() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(20), dp(24), dp(20), dp(24));
        return p;
    }

    TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setPadding(0, dp(10), 0, dp(2));
        return t;
    }

    /** 分段选择按钮：选中态填充强调色，未选中为描边 */
    MaterialButton segmented(String s, boolean active, View.OnClickListener l) {
        MaterialButton b = new MaterialButton(this, null,
                active ? com.google.android.material.R.attr.materialButtonStyle
                        : com.google.android.material.R.attr.materialButtonOutlinedStyle);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setCornerRadius(dp(10));
        b.setInsetTop(0);
        b.setInsetBottom(0);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(36));
        b.setOnClickListener(l);
        if (active) {
            b.setBackgroundTintList(ColorStateList.valueOf(Ui.accent(this)));
            b.setTextColor(Ui.onAccent(this));
        } else {
            b.setTextColor(Ui.textBody(this));
            b.setStrokeColor(ColorStateList.valueOf(Ui.fieldStroke(this)));
        }
        return b;
    }

    Button button(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    /** 当前安装版本（界面上显示，方便确认装的是哪一版） */
    String appVer() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }
}
