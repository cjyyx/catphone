package com.cjy.catphone;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 通知入库过滤器。规则是结构化数据（JSON 存 prefs `filter_rules_v2`），由通知页的表单维护。
 *
 * 一条规则 = 应用 + 标题条件 + 正文条件。**每个条件都可以留空（= 不限定）**，
 * 所有非空条件都满足才算命中；命中即不入库（历史数据不动）。
 *
 * 条件的 JSON 形状：
 *   {"field":"title|text|any", "mode":"contains|regex", "text":"...",
 *    "lenOp":0|1|2|3, "len":40, "lenField":"text|title|both"}
 *   field   : 比对哪段文字；any = 标题+正文拼一起（旧格式迁移用）
 *   lenOp   : 0 不限 / 1 ≥ / 2 ≤ / 3 ＝；lenField 只在 field=any 时用得上
 *
 * 旧版（单条件 + lenField）会在读取时自动迁移成一条 field="any" 的条件，行为不变。
 */
final class Filters {

    static final String KEY = "filter_rules_v2";
    /** v1（纯文本行）键，仅用于一次性迁移 */
    private static final String KEY_V1 = "filters";

    private static volatile String cachedRaw = null;
    private static volatile List<Rule> cached = new ArrayList<Rule>();

    /** 本次进程启动后被挡下多少条（界面与 status 接口用） */
    static volatile long FILTERED = 0;

    // ------------------------------------------------------------ 条件

    static final class Cond {
        String field = "text";        // title / text / any
        String mode = "contains";     // contains / regex
        String text = "";
        int lenOp = 0;                // 0 不限 / 1 ≥ / 2 ≤ / 3 ＝
        int len = 0;
        String lenField = "text";     // 仅 field=any 时用于算长度

        Cond() {
        }

        Cond(String field) {
            this.field = field;
        }

        boolean isEmpty() {
            return (text == null || text.isEmpty()) && lenOp == 0;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("field", field);
                o.put("mode", mode);
                o.put("text", text);
                o.put("lenOp", lenOp);
                o.put("len", len);
            } catch (Exception ignored) {
            }
            return o;
        }

        static Cond fromJson(JSONObject o) {
            Cond c = new Cond();
            c.field = o.optString("field", "text");
            c.mode = o.optString("mode", "contains");
            c.text = o.optString("text", "");
            c.lenOp = o.optInt("lenOp", 0);
            c.len = o.optInt("len", 0);
            c.lenField = o.optString("lenField", "text");
            // 迁移来的规则一律标成 regex，普通文字用「包含」更直观
            if ("regex".equals(c.mode) && !c.text.isEmpty() && !hasRegexMeta(c.text)) {
                c.mode = "contains";
            }
            return c;
        }

        /** 界面上这句话：标题含「xx」 长度≤40字 */
        String sentence() {
            StringBuilder sb = new StringBuilder();
            sb.append("title".equals(field) ? "标题" : "text".equals(field) ? "正文" : "内容");
            if (text != null && !text.isEmpty()) {
                sb.append("regex".equals(mode) ? "匹配 /" + text + "/" : "含「" + text + "」");
            }
            if (lenOp != 0) {
                String op = lenOp == 1 ? "≥" : lenOp == 2 ? "≤" : "＝";
                if (text != null && !text.isEmpty()) sb.append(" 且");
                sb.append("长度").append(op).append(len).append("字");
            }
            return sb.toString();
        }
    }

    // ------------------------------------------------------------ 规则

    static final class Rule {
        String app = "";
        String name = "";
        boolean enabled = true;
        List<Cond> conds = new ArrayList<Cond>();

        boolean sameAs(Rule o) {
            return o != null && app.equals(o.app) && sentence().equals(o.sentence());
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("app", app);
                o.put("name", name);
                o.put("enabled", enabled);
                JSONArray arr = new JSONArray();
                for (Cond c : conds) if (!c.isEmpty()) arr.put(c.toJson());
                o.put("conds", arr);
            } catch (Exception ignored) {
            }
            return o;
        }

        static Rule fromJson(JSONObject o) {
            Rule r = new Rule();
            r.app = o.optString("app", "");
            r.name = o.optString("name", "");
            r.enabled = o.optBoolean("enabled", true);
            JSONArray arr = o.optJSONArray("conds");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    try {
                        r.conds.add(Cond.fromJson(arr.getJSONObject(i)));
                    } catch (Throwable ignored) {
                    }
                }
            } else {
                // 旧格式：单条件 match/text/lenOp/len/lenField → 转成 field=any
                Cond c = new Cond("any");
                c.mode = o.optString("match", "contains");
                c.text = o.optString("text", "");
                c.lenOp = o.optInt("lenOp", 0);
                c.len = o.optInt("len", 0);
                c.lenField = o.optString("lenField", "text");
                if ("regex".equals(c.mode) && !c.text.isEmpty() && !hasRegexMeta(c.text)) {
                    c.mode = "contains";
                }
                if (!c.isEmpty()) r.conds.add(c);
            }
            return r;
        }

        /** 一句话讲清这条规则 */
        String sentence() {
            StringBuilder sb = new StringBuilder();
            sb.append(app == null || app.isEmpty() ? "任意应用"
                    : (name == null || name.isEmpty() ? app : name));
            List<String> parts = new ArrayList<String>();
            for (Cond c : conds) if (!c.isEmpty()) parts.add(c.sentence());
            if (parts.isEmpty()) sb.append(" · 不限内容");
            else for (String p : parts) sb.append(" · ").append(p);
            if (!enabled) sb.append(" · 已停用");
            return sb.toString();
        }
    }

    // ------------------------------------------------------------ 读写

    private static String rawOf(Context c) {
        SharedPreferences sp = Prefs.get(c);
        if (sp.contains(KEY)) return sp.getString(KEY, "[]");
        String v1 = sp.contains(KEY_V1) ? sp.getString(KEY_V1, "") : null;
        List<Rule> init = (v1 != null && !v1.trim().isEmpty()) ? parseV1(v1) : defaults();
        save(c, init);
        return Prefs.get(c).getString(KEY, "[]");
    }

    static List<Rule> list(Context c) {
        String raw = rawOf(c);
        if (raw.equals(cachedRaw)) return new ArrayList<Rule>(cached);
        List<Rule> out = new ArrayList<Rule>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                Rule r = Rule.fromJson(arr.getJSONObject(i));
                if (r.name.isEmpty() && r.app.indexOf('.') >= 0) {
                    try {
                        String lb = NotifyDb.label(c, r.app);
                        if (lb != null && !lb.isEmpty() && !lb.equals(r.app)) r.name = lb;
                    } catch (Throwable ignored) {
                    }
                }
                out.add(r);
            }
        } catch (Throwable ignored) {
        }
        cachedRaw = raw;
        cached = out;
        return new ArrayList<Rule>(out);
    }

    static void save(Context c, List<Rule> rules) {
        JSONArray arr = new JSONArray();
        for (Rule r : rules) arr.put(r.toJson());
        String raw = arr.toString();
        Prefs.get(c).edit().putString(KEY, raw).apply();
        cachedRaw = raw;
        cached = new ArrayList<Rule>(rules);
    }

    static void add(Context c, Rule r) {
        List<Rule> rs = list(c);
        rs.add(0, r);
        save(c, rs);
    }

    static void remove(Context c, Rule r) {
        List<Rule> rs = list(c);
        for (int i = 0; i < rs.size(); i++) {
            if (rs.get(i).sameAs(r)) {
                rs.remove(i);
                break;
            }
        }
        save(c, rs);
    }

    static void update(Context c, Rule oldRule, Rule newRule) {
        List<Rule> rs = list(c);
        for (int i = 0; i < rs.size(); i++) {
            if (rs.get(i).sameAs(oldRule)) {
                rs.set(i, newRule);
                break;
            }
        }
        save(c, rs);
    }

    /** 默认规则：两家刷屏的，条件都落在标题上；不设长度（长度设了反而容易 0 命中） */
    static List<Rule> defaults() {
        List<Rule> out = new ArrayList<Rule>();
        out.add(mk("com.github.metacubex.clash.meta", "Clash Meta for Android", "TapFog"));
        out.add(mk("com.w.appusage", "屏幕使用时间", "锁定剩余"));
        return out;
    }

    private static Rule mk(String app, String name, String titleText) {
        Rule r = new Rule();
        r.app = app;
        r.name = name;
        Cond c = new Cond("title");
        c.text = titleText;
        r.conds.add(c);
        return r;
    }

    private static boolean hasRegexMeta(String s) {
        String meta = "\\^$.|?*+()[]{}";
        for (int i = 0; i < s.length(); i++) if (meta.indexOf(s.charAt(i)) >= 0) return true;
        return false;
    }

    /** v1 文本格式：应用 | 正则 | <=40 */
    private static List<Rule> parseV1(String raw) {
        List<Rule> out = new ArrayList<Rule>();
        for (String line : raw.split("\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            String[] p = s.split("\\|");
            if (p.length < 2) continue;
            Rule r = new Rule();
            r.app = p[0].trim();
            Cond c = new Cond("any");
            c.text = p[1].trim();
            c.mode = c.text.isEmpty() ? "contains" : "regex";
            if (".*".equals(c.text) || ".+".equals(c.text)) {
                c.text = "";
                c.mode = "contains";
            }
            if (p.length > 2) {
                String t = p[2].trim();
                try {
                    if (t.startsWith(">=")) { c.lenOp = 1; c.len = Integer.parseInt(t.substring(2).trim()); }
                    else if (t.startsWith("<=")) { c.lenOp = 2; c.len = Integer.parseInt(t.substring(2).trim()); }
                    else if (t.startsWith(">")) { c.lenOp = 1; c.len = Integer.parseInt(t.substring(1).trim()) + 1; }
                    else if (t.startsWith("<")) { c.lenOp = 2; c.len = Integer.parseInt(t.substring(1).trim()) - 1; }
                    else if (t.startsWith("=")) { c.lenOp = 3; c.len = Integer.parseInt(t.substring(1).trim()); }
                } catch (Throwable ignored) {
                    c.lenOp = 0;
                }
            }
            if (!c.isEmpty()) r.conds.add(c);
            out.add(r);
        }
        return out.isEmpty() ? defaults() : out;
    }

    // ------------------------------------------------------------ 判定

    /** @return true = 命中规则，这条通知不要入库 */
    static boolean drop(Context c, String pkg, String appName, String title, String text) {
        boolean hit = matchesAny(list(c), pkg, appName, title, text);
        if (hit) FILTERED++;
        return hit;
    }

    /** 一组规则里有没有命中的（入库判定与「按规则清理历史」共用同一套逻辑） */
    static boolean matchesAny(List<Rule> rs, String pkg, String appName, String title, String text) {
        if (rs == null || rs.isEmpty()) return false;
        for (Rule r : rs) {
            if (!r.enabled) continue;
            if (!appMatch(r, pkg, appName)) continue;
            boolean ok = true;
            for (Cond c : r.conds) {
                if (c.isEmpty()) continue;                  // 留空 = 无条件
                if (!condMatch(c, title, text)) {
                    ok = false;
                    break;
                }
            }
            if (ok && !r.conds.isEmpty()) return true;
            if (ok && r.conds.isEmpty() && !r.app.isEmpty()) return true;   // 只按应用拦
        }
        return false;
    }

    private static boolean appMatch(Rule r, String pkg, String appName) {
        if (r.app == null || r.app.isEmpty()) return true;
        String p = pkg == null ? "" : pkg;
        String an = appName == null ? "" : appName;
        if (r.app.indexOf('.') >= 0) return r.app.equalsIgnoreCase(p);
        return an.toLowerCase().contains(r.app.toLowerCase());
    }

    private static boolean condMatch(Cond c, String title, String text) {
        String tt = title == null ? "" : title;
        String bx = text == null ? "" : text;
        String hay = "title".equals(c.field) ? tt
                : "text".equals(c.field) ? bx
                : tt + "\n" + bx;
        if (c.text != null && !c.text.isEmpty()) {
            if ("regex".equals(c.mode)) {
                try {
                    if (!Pattern.compile(c.text, Pattern.CASE_INSENSITIVE).matcher(hay).find()) return false;
                } catch (PatternSyntaxException e) {
                    return false;           // 正则写错就当不命中，不误杀
                }
            } else if (!hay.toLowerCase().contains(c.text.toLowerCase())) {
                return false;
            }
        }
        if (c.lenOp != 0) {
            int n = "title".equals(c.field) ? tt.length()
                    : "text".equals(c.field) ? bx.length()
                    : "title".equals(c.lenField) ? tt.length()
                    : "both".equals(c.lenField) ? tt.length() + bx.length()
                    : bx.length();
            if (c.lenOp == 1 && n < c.len) return false;
            if (c.lenOp == 2 && n > c.len) return false;
            if (c.lenOp == 3 && n != c.len) return false;
        }
        return true;
    }
}
