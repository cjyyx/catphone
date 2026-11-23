package com.cjy.catphone;

import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 通知历史库（v2）。
 *
 * 设计原则：**不设条数上限，不做 prune**；能拿到的字段全部落库，
 * 包括小图标/大图标的压缩位图、以及整条 Notification 的原始 parcel。
 *
 * 原始 parcel 的用途：Notification 里的 contentIntent 是个 PendingIntent，
 * 本质是 system_server 里的一张凭证，没法单独序列化成文本；但整条 Notification
 * 的 parcel 里**包着**它。所以把 parcel 整块存下来，点击时反序列化就能拿到
 * PendingIntent 去 send()。凭证还有效 → 精确跳转；失效 → 退回启动 App。
 *
 * 为什么用裸 SQLiteOpenHelper 而不是 Room：项目没启用 AndroidX。
 */
public class NotifyDb extends SQLiteOpenHelper {

    private static final String NAME = "notify.db";
    private static final int VER = 2;

    private static NotifyDb INST;

    public static synchronized NotifyDb get(Context c) {
        if (INST == null) INST = new NotifyDb(c.getApplicationContext());
        return INST;
    }

    private NotifyDb(Context c) {
        super(c, NAME, null, VER);
    }

    /** v1 -> v2 需要补的列：{列名, 类型} */
    private static final String[][] V2_COLS = {
            {"nid", "INTEGER"},          // sbn.getId()
            {"tag", "TEXT"},
            {"when_ts", "INTEGER"},      // notification.when（App 自己声明的时间）
            {"channel", "TEXT"},         // channelId
            {"group_key", "TEXT"},
            {"sort_key", "TEXT"},
            {"category", "TEXT"},
            {"ticker", "TEXT"},
            {"info", "TEXT"},            // EXTRA_INFO_TEXT
            {"summary", "TEXT"},         // EXTRA_SUMMARY_TEXT
            {"text_lines", "TEXT"},      // EXTRA_TEXT_LINES / InboxStyle / MessagingStyle 多行
            {"messages", "TEXT"},        // MessagingStyle 会话（JSON 数组）
            {"progress", "INTEGER"},
            {"progress_max", "INTEGER"},
            {"number", "INTEGER"},
            {"color", "INTEGER"},
            {"flags", "INTEGER"},
            {"defaults", "INTEGER"},
            {"priority", "INTEGER"},
            {"visibility", "INTEGER"},
            {"ongoing", "INTEGER"},
            {"clearable", "INTEGER"},
            {"sound", "TEXT"},
            {"vibrate", "TEXT"},
            {"actions", "TEXT"},         // 通知按钮标题（JSON 数组）
            {"icon_small", "BLOB"},
            {"icon_large", "BLOB"},
            {"icon_small_name", "TEXT"},
            {"icon_large_name", "TEXT"},
            {"intent_pkg", "TEXT"},      // contentIntent 的创建者包名
            {"raw", "BLOB"},             // 整条 Notification 的 parcel
            {"extras_json", "TEXT"},     // 其余 extras 的文本快照
            {"noise", "INTEGER"},        // 1 = 系统噪音（「XX正在运行」之类）
    };

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE noti ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "ts INTEGER NOT NULL,"
                + "pkg TEXT NOT NULL,"
                + "app TEXT,"
                + "title TEXT,"
                + "text TEXT,"
                + "sub TEXT,"
                + "big TEXT,"
                + "key TEXT"
                + ")");
        addColumns(db, false);
        createIndexes(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        if (oldV < 2) {
            addColumns(db, true);
            createIndexes(db);
        }
    }

    private void createIndexes(SQLiteDatabase db) {
        try {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_noti_ts ON noti(ts DESC)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_noti_pkg ON noti(pkg)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_noti_key ON noti(key)");
        } catch (Throwable ignored) {
        }
    }

    /** 加列。exists=true 走升级路径（先查已有列再 ALTER）。 */
    private void addColumns(SQLiteDatabase db, boolean exists) {
        java.util.Set<String> have = new java.util.HashSet<>();
        if (exists) {
            try (Cursor cur = db.rawQuery("PRAGMA table_info(noti)", null)) {
                while (cur.moveToNext()) have.add(cur.getString(1));
            } catch (Throwable ignored) {
            }
        }
        for (String[] c : V2_COLS) {
            if (have.contains(c[0])) continue;
            try {
                db.execSQL("ALTER TABLE noti ADD COLUMN " + c[0] + " " + c[1]);
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ 写入

    /**
     * 插一条。同 key 且同一毫秒的重复通知丢弃（很多 App 连发同一个 key）。
     * 不再有任何条数上限。
     */
    void insert(Context ctx, JSONObject o) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            String key = o.optString("key", "");
            long ts = o.optLong("time", System.currentTimeMillis());
            if (!key.isEmpty()) {
                try (Cursor c = db.rawQuery("SELECT id FROM noti WHERE key=? AND ts=? LIMIT 1",
                        new String[]{key, String.valueOf(ts)})) {
                    if (c.moveToFirst()) return;
                }
            }

            ContentValues v = new ContentValues();
            v.put("ts", ts);
            v.put("pkg", o.optString("pkg", ""));
            v.put("app", o.optString("app", label(ctx, o.optString("pkg", ""))));
            v.put("title", o.optString("title", ""));
            v.put("text", o.optString("text", ""));
            v.put("sub", o.optString("sub", ""));
            v.put("big", o.optString("big", ""));
            v.put("key", key);
            v.put("nid", o.optInt("nid", 0));
            v.put("tag", o.optString("tag", ""));
            v.put("when_ts", o.optLong("when", ts));
            v.put("channel", o.optString("channel", ""));
            v.put("group_key", o.optString("group", ""));
            v.put("sort_key", o.optString("sort", ""));
            v.put("category", o.optString("category", ""));
            v.put("ticker", o.optString("ticker", ""));
            v.put("info", o.optString("info", ""));
            v.put("summary", o.optString("summary", ""));
            v.put("text_lines", o.optString("text_lines", ""));
            v.put("messages", o.optString("messages", ""));
            v.put("progress", o.optInt("progress", -1));
            v.put("progress_max", o.optInt("progress_max", -1));
            v.put("number", o.optInt("number", -1));
            v.put("color", o.optInt("color", 0));
            v.put("flags", o.optInt("flags", 0));
            v.put("defaults", o.optInt("defaults", 0));
            v.put("priority", o.optInt("priority", 0));
            v.put("visibility", o.optInt("visibility", 0));
            v.put("ongoing", o.optBoolean("ongoing", false) ? 1 : 0);
            v.put("clearable", o.optBoolean("clearable", true) ? 1 : 0);
            v.put("sound", o.optString("sound", ""));
            v.put("vibrate", o.optString("vibrate", ""));
            v.put("actions", o.optString("actions", ""));
            v.put("extras_json", o.optString("extras_json", ""));
            v.put("noise", o.optBoolean("noise", false) ? 1 : 0);

            byte[] sm = b64(o.optString("icon_small_b64", ""));
            if (sm != null) v.put("icon_small", sm);
            byte[] lg = b64(o.optString("icon_large_b64", ""));
            if (lg != null) v.put("icon_large", lg);

            db.insertOrThrow("noti", null, v);
        } catch (Throwable ignored) {
            // 写失败（比如存储满）就丢这一条：按用户的要求不做任何保护
        }
    }

    private static byte[] b64(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            return Base64.decode(s, Base64.NO_WRAP);
        } catch (Throwable t) {
            return null;
        }
    }

    private static final Map<String, String> LABELS = new HashMap<>();

    static String label(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        String hit = LABELS.get(pkg);
        if (hit != null) return hit;
        String name = pkg;
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            name = String.valueOf(pm.getApplicationLabel(ai));
        } catch (Throwable ignored) {
        }
        LABELS.put(pkg, name);
        return name;
    }

    // ------------------------------------------------------------------ 查询

    /**
     * 条件查询。args 支持：
     *   pkg        包名精确
     *   q          关键字（title/text/big/app/text_lines）
     *   since/until 毫秒
     *   hide_noise 1 = 排除系统噪音
     *   unread     1 = 只看没点开过的
     *   limit      默认 100，最大 5000
     *   offset
     *   with_blob  1 = 顺带返回图标/原始 parcel 的 base64（CLI 用；界面按需单独取）
     */
    JSONObject query(JSONObject args) throws Exception {
        if (args == null) args = new JSONObject();
        List<String> where = new ArrayList<>();
        List<String> params = new ArrayList<>();

        String pkg = args.optString("pkg", "");
        if (!pkg.isEmpty()) {
            where.add("pkg=?");
            params.add(pkg);
        }
        long since = args.optLong("since", 0);
        if (since > 0) {
            where.add("ts>=?");
            params.add(String.valueOf(since));
        }
        long until = args.optLong("until", 0);
        if (until > 0) {
            where.add("ts<?");
            params.add(String.valueOf(until));
        }
        String q = args.optString("q", "");
        if (!q.isEmpty()) {
            where.add("(title LIKE ? OR text LIKE ? OR big LIKE ? OR app LIKE ? OR text_lines LIKE ?)");
            String like = "%" + q + "%";
            for (int i = 0; i < 5; i++) params.add(like);
        }
        if (args.optInt("hide_noise", 0) == 1) where.add("COALESCE(noise,0)=0");

        String whereSql = where.isEmpty() ? "" : (" WHERE " + String.join(" AND ", where));
        int limit = args.optInt("limit", 100);
        if (limit <= 0) limit = 100;
        if (limit > 5000) limit = 5000;
        int offset = Math.max(args.optInt("offset", 0), 0);
        boolean withBlob = args.optInt("with_blob", 0) == 1;

        SQLiteDatabase db = getReadableDatabase();
        long total = count(where, params);

        JSONArray arr = new JSONArray();
        String sql = "SELECT id,ts,pkg,app,title,text,sub,big,channel,noise,ongoing,key,"
                + "(icon_small IS NOT NULL) AS has_small"
                + (withBlob ? ",icon_small,icon_large,extras_json" : "")
                + " FROM noti" + whereSql + " ORDER BY ts DESC LIMIT " + limit + " OFFSET " + offset;
        try (Cursor c = db.rawQuery(sql, params.isEmpty() ? null : params.toArray(new String[0]))) {
            // 一律按列名取，避免以后加列把下标搞错
            int iId = c.getColumnIndexOrThrow("id");
            int iTs = c.getColumnIndexOrThrow("ts");
            int iPkg = c.getColumnIndexOrThrow("pkg");
            int iApp = c.getColumnIndexOrThrow("app");
            int iTitle = c.getColumnIndexOrThrow("title");
            int iText = c.getColumnIndexOrThrow("text");
            int iSub = c.getColumnIndexOrThrow("sub");
            int iBig = c.getColumnIndexOrThrow("big");
            int iChannel = c.getColumnIndexOrThrow("channel");
            int iNoise = c.getColumnIndexOrThrow("noise");
            int iOngoing = c.getColumnIndexOrThrow("ongoing");
            int iKey = c.getColumnIndexOrThrow("key");
            int iHasSmall = c.getColumnIndexOrThrow("has_small");
            int iSm = withBlob ? c.getColumnIndexOrThrow("icon_small") : -1;
            int iLg = withBlob ? c.getColumnIndexOrThrow("icon_large") : -1;
            int iExtras = withBlob ? c.getColumnIndexOrThrow("extras_json") : -1;

            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                long ts = c.getLong(iTs);
                o.put("id", c.getLong(iId));
                o.put("ts", ts);
                o.put("time", fmt(ts));
                o.put("pkg", nz(c.getString(iPkg)));
                o.put("app", nz(c.getString(iApp)));
                o.put("title", nz(c.getString(iTitle)));
                o.put("text", nz(c.getString(iText)));
                o.put("sub", nz(c.getString(iSub)));
                o.put("big", nz(c.getString(iBig)));
                o.put("channel", nz(c.getString(iChannel)));
                o.put("noise", c.getInt(iNoise));
                o.put("ongoing", c.getInt(iOngoing));
                o.put("key", nz(c.getString(iKey)));
                o.put("has_small", c.getInt(iHasSmall));
                if (withBlob) {
                    byte[] sm = c.isNull(iSm) ? null : c.getBlob(iSm);
                    byte[] lg = c.isNull(iLg) ? null : c.getBlob(iLg);
                    o.put("icon_small_b64", sm == null ? "" : Base64.encodeToString(sm, Base64.NO_WRAP));
                    o.put("icon_large_b64", lg == null ? "" : Base64.encodeToString(lg, Base64.NO_WRAP));
                    o.put("extras_json", nz(c.getString(iExtras)));
                }
                arr.put(o);
            }
        }

        JSONObject d = new JSONObject();
        d.put("items", arr);
        d.put("count", arr.length());
        d.put("total", total);
        d.put("limit", limit);
        d.put("offset", offset);
        return d;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 取图标字节（界面按需取，避免一次查 200 行把 JSON 撑爆） */
    byte[] iconBytes(long id, boolean large) {
        String col = large ? "icon_large" : "icon_small";
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT " + col + " FROM noti WHERE id=? AND " + col + " IS NOT NULL",
                new String[]{String.valueOf(id)})) {
            if (c.moveToFirst()) return c.getBlob(0);
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 取单条的 pkg / intent_pkg，跳转兜底用 */
    String[] jumpInfo(long id) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT pkg, intent_pkg FROM noti WHERE id=?",
                new String[]{String.valueOf(id)})) {
            if (c.moveToFirst()) return new String[]{nz(c.getString(0)), nz(c.getString(1))};
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 单条通知的全部字段（跳过图标二进制），给「点按看详情」用 */
    JSONObject detail(long id) {
        JSONObject o = new JSONObject();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT * FROM noti WHERE id=? LIMIT 1", new String[]{String.valueOf(id)})) {
            if (!c.moveToFirst()) return o;
            for (int i = 0; i < c.getColumnCount(); i++) {
                String name = c.getColumnName(i);
                if ("icon_small".equals(name) || "icon_large".equals(name)) continue;
                switch (c.getType(i)) {
                    case Cursor.FIELD_TYPE_NULL:
                        o.put(name, "");
                        break;
                    case Cursor.FIELD_TYPE_INTEGER:
                        o.put(name, c.getLong(i));
                        break;
                    case Cursor.FIELD_TYPE_FLOAT:
                        o.put(name, c.getDouble(i));
                        break;
                    default:
                        o.put(name, c.getString(i) == null ? "" : c.getString(i));
                }
            }
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** 筛选用的应用列表：pkg + 显示名 + 条数 */
    JSONArray apps() {
        JSONArray arr = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT pkg, app, COUNT(*) n FROM noti GROUP BY pkg ORDER BY n DESC", null)) {
            while (c.moveToNext()) {
                arr.put(new JSONObject()
                        .put("pkg", nz(c.getString(0)))
                        .put("app", nz(c.getString(1)))
                        .put("n", c.getLong(2)));
            }
        } catch (Throwable ignored) {
        }
        return arr;
    }

    /** 统计：总数、最活跃的 App、最早一条 */
    JSONObject stats() throws Exception {
        SQLiteDatabase db = getReadableDatabase();
        JSONObject d = new JSONObject();
        d.put("total", count(new ArrayList<>(), new ArrayList<>()));

        JSONArray top = new JSONArray();
        try (Cursor c = db.rawQuery(
                "SELECT pkg,app,COUNT(*) n FROM noti GROUP BY pkg ORDER BY n DESC LIMIT 20", null)) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("pkg", nz(c.getString(0)));
                o.put("app", nz(c.getString(1)));
                o.put("n", c.getLong(2));
                top.put(o);
            }
        }
        d.put("top", top);

        try (Cursor t = db.rawQuery("SELECT MIN(ts),MAX(ts) FROM noti", null)) {
            if (t.moveToFirst()) {
                d.put("first", t.getLong(0));
                d.put("last", t.getLong(1));
                if (t.getLong(0) > 0) {
                    d.put("first_time", fmt(t.getLong(0)));
                    d.put("last_time", fmt(t.getLong(1)));
                }
            }
        }
        return d;
    }

    /** 从外部快照库补写记录（同 key+ts 视为同一条，不重复）；返回导入条数，-1 = 出错 */
    /** 快照补写用的列清单（不含 id，避免主键冲突） */
    private static final String IMPORT_COLS =
            "ts, pkg, app, title, text, sub, big, key, nid, tag, when_ts, channel, group_key, sort_key, category, ticker, info, summary, text_lines, messages, progress, progress_max, number, color, flags, defaults, priority, visibility, ongoing, clearable, sound, vibrate, actions, icon_small, icon_large, icon_small_name, icon_large_name, intent_pkg, raw, extras_json, noise, read";

    /** 从外部快照库补写记录（同 key+ts 视为同一条，不重复）；返回导入条数，-1 = 出错 */
    int importFrom(String snapPath) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            String p = snapPath.replace("'", "''");
            db.execSQL("ATTACH DATABASE '" + p + "' AS src");
            int n;
            try {
                int before = (int) android.database.DatabaseUtils.queryNumEntries(db, "noti");
                db.execSQL("INSERT OR IGNORE INTO noti (" + IMPORT_COLS + ")"
                        + " SELECT " + IMPORT_COLS + " FROM src.noti s"
                        + " WHERE NOT EXISTS (SELECT 1 FROM noti m"
                        + " WHERE m.key = s.key AND m.ts = s.ts)");
                int after = (int) android.database.DatabaseUtils.queryNumEntries(db, "noti");
                n = after - before;
            } finally {
                db.execSQL("DETACH DATABASE src");
            }
            return n;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 按过滤规则统计库里已有多少条命中（-1 = 出错） */
    int countByRules(Context ctx, java.util.List<Filters.Rule> rules) {
        if (rules == null || rules.isEmpty()) return 0;
        try {
            android.database.Cursor c = getReadableDatabase().rawQuery(
                    "SELECT pkg,app,title,text FROM noti", null);
            int n = 0;
            try {
                while (c.moveToNext()) {
                    if (Filters.matchesAny(rules, c.getString(0), c.getString(1),
                            c.getString(2), c.getString(3))) n++;
                }
            } finally {
                c.close();
            }
            return n;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 按过滤规则删除库里已有记录；返回删除条数（-1 = 出错） */
    int purgeByRules(Context ctx, java.util.List<Filters.Rule> rules) {
        if (rules == null || rules.isEmpty()) return 0;
        try {
            SQLiteDatabase db = getWritableDatabase();
            java.util.ArrayList<Long> ids = new java.util.ArrayList<>();
            android.database.Cursor c = db.rawQuery("SELECT id,pkg,app,title,text FROM noti", null);
            try {
                while (c.moveToNext()) {
                    if (Filters.matchesAny(rules, c.getString(1), c.getString(2),
                            c.getString(3), c.getString(4))) ids.add(c.getLong(0));
                }
            } finally {
                c.close();
            }
            if (ids.isEmpty()) return 0;
            db.beginTransaction();
            try {
                for (int i = 0; i < ids.size(); i += 400) {   // 分批，别拼出一条巨长 SQL
                    StringBuilder sb = new StringBuilder("DELETE FROM noti WHERE id IN (");
                    int end = Math.min(ids.size(), i + 400);
                    for (int j = i; j < end; j++) {
                        if (j > i) sb.append(',');
                        sb.append(ids.get(j));
                    }
                    sb.append(')');
                    db.execSQL(sb.toString());
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            return ids.size();
        } catch (Throwable t) {
            return -1;
        }
    }

    private int count(List<String> where, List<String> params) {
        try {
            SQLiteDatabase db = getReadableDatabase();
            try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM noti"
                            + (where.isEmpty() ? "" : " WHERE " + String.join(" AND ", where)),
                    params.isEmpty() ? null : params.toArray(new String[0]))) {
                return c.moveToFirst() ? c.getInt(0) : 0;
            }
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 时间戳 → "MM-dd HH:mm:ss"，用 Calendar 而不是 SimpleDateFormat（后者有全局锁） */
    static String fmt(long ms) {
        if (ms <= 0) return "";
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ms);
        return String.format("%02d-%02d %02d:%02d:%02d",
                c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH),
                c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE),
                c.get(java.util.Calendar.SECOND));
    }
}
