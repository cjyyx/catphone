package com.cjy.catphone;

import android.content.Context;
import android.content.SharedPreferences;

/** 配置：主机地址和连接密钥。 */
public class Prefs {
    /** 默认主机地址由构建注入（local.properties 的 catphone.defaultBase），仓库里不留值。 */
    public static final String DEFAULT_BASE = BuildConfig.DEFAULT_BASE;

    public static SharedPreferences get(Context c) {
        return c.getSharedPreferences("catphone", Context.MODE_PRIVATE);
    }

    public static String base(Context c) {
        return get(c).getString("base", DEFAULT_BASE);
    }

    public static String token(Context c) {
        return get(c).getString("token", "");
    }

    public static void save(Context c, String base, String token) {
        get(c).edit().putString("base", base).putString("token", token).apply();
    }
}
