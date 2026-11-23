package com.cjy.catphone;

import android.content.Context;
import android.graphics.Color;

/**
 * 主题色板（深色 / 亮色两套）。
 *
 * 为什么集中在一处：界面是代码手写的，之前颜色散落在 20 多处字面量里，
 * 想加亮色就得改到怀疑人生，而且一漏就是「白底白字」那种看不见的 bug。
 * 现在所有取色都过这里，加主题只改这一份。
 *
 * 开关存在 prefs 的 theme 键（"dark" 默认 / "light"），Activity 在
 * super.onCreate 之前 setTheme，切换后 recreate()。
 */
final class Ui {

    static boolean light(Context c) {
        return "light".equals(Prefs.get(c).getString("theme", "dark"));
    }

    static void setLight(Context c, boolean light) {
        Prefs.get(c).edit().putString("theme", light ? "light" : "dark").apply();
    }

    private static int pick(Context c, String dark, String light) {
        return Color.parseColor(light(c) ? light : dark);
    }

    /** 页面底色 */
    static int bg(Context c) {
        return pick(c, "#141619", "#F4F5F7");
    }

    /** 卡片 / 对话框内容底色 */
    static int surface(Context c) {
        return pick(c, "#1B1F24", "#FFFFFF");
    }

    /** 列表行、输入框里那种比卡片再深/再浅一层的底 */
    static int rowBg(Context c) {
        return pick(c, "#22262B", "#EDEFF2");
    }

    /** 卡片描边 */
    static int stroke(Context c) {
        return pick(c, "#262B31", "#DBDEE3");
    }

    /** 输入框描边 */
    static int fieldStroke(Context c) {
        return pick(c, "#3A4048", "#C3C8CF");
    }

    /** 底部 tab 栏 */
    static int barBg(Context c) {
        return pick(c, "#1F2226", "#FFFFFF");
    }

    /** 主文字 */
    static int textPrimary(Context c) {
        return pick(c, "#E8EAED", "#15171A");
    }

    /** 正文文字（比主文字弱一档） */
    static int textBody(Context c) {
        return pick(c, "#C9CDD2", "#33373D");
    }

    /** 次要文字：说明、时间、应用名 */
    static int textSecondary(Context c) {
        return pick(c, "#9AA0A6", "#5F666E");
    }

    /** 弱化文字：空状态、占位、已停用 */
    static int textFaint(Context c) {
        return pick(c, "#6B7178", "#9AA0A6");
    }

    /** 强调色（按钮、选中态） */
    static int accent(Context c) {
        return pick(c, "#4FC3F7", "#0277BD");
    }

    /** 强调色上的文字 */
    static int onAccent(Context c) {
        return pick(c, "#0B0E11", "#FFFFFF");
    }
}
