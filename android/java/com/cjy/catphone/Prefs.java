package com.cjy.catphone;

import android.content.Context;
import android.content.SharedPreferences;

/** 配置：主机地址和连接密钥。 */
public class Prefs {
    public static SharedPreferences get(Context c) {
        return c.getSharedPreferences("catphone", Context.MODE_PRIVATE);
    }

    public static String base(Context c) {
        return get(c).getString("base", "https://<主机IP>:7788");
    }

    public static String token(Context c) {
        return get(c).getString("token", "");
    }

    public static void save(Context c, String base, String token) {
        get(c).edit().putString("base", base).putString("token", token).apply();
    }
}
