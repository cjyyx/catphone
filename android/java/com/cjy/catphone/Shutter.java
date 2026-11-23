package com.cjy.catphone;

import android.app.Activity;
import android.os.Bundle;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 前台承载 Activity：只负责「把相机/麦克风用起来」这一件事。
 *
 * 为什么必须这么做：Android 14+ 禁止后台进程访问相机和麦克风（哪怕你有前台服务和权限，
 * 切 FGS 类型也会被 "the app must be in the eligible state" 打回）。唯一正路是让操作发生在前台 Activity。
 * 所以 Service 收到 camera.photo / mic.rec 时，拉起这个透明 Activity，做完写结果文件，自己退出。
 */
public class Shutter extends Activity {

    static final String RESULT_FILE = "shutter.json";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        final String mode = getIntent().getStringExtra("mode");
        final String raw = getIntent().getStringExtra("args");

        new Thread(() -> {
            JSONObject r = new JSONObject();
            try {
                JSONObject a = new JSONObject(raw == null ? "{}" : raw);
                File f;
                if ("photo".equals(mode)) {
                    boolean front = "front".equals(a.optString("facing", "back"));
                    File out = new File(a.optString("path",
                            "/sdcard/DCIM/catphone/cam_" + System.currentTimeMillis() + ".jpg"));
                    f = Cam.shoot(this, front, out);
                    r.put("facing", front ? "front" : "back");
                } else {
                    int sec = a.optInt("seconds", 5);
                    File out = new File(a.optString("path",
                            "/sdcard/Recordings/catphone/rec_" + System.currentTimeMillis() + ".m4a"));
                    f = Mic.record(out, sec);
                    r.put("seconds", sec);
                }
                r.put("ok", true).put("path", f.getAbsolutePath()).put("size", f.length());
            } catch (Throwable t) {
                try {
                    r.put("ok", false).put("error", String.valueOf(t));
                } catch (Exception ignored) {
                }
            }
            try {
                FileOutputStream o = new FileOutputStream(new File(getFilesDir(), RESULT_FILE));
                o.write(r.toString().getBytes("UTF-8"));
                o.close();
            } catch (Exception ignored) {
            }
            runOnUiThread(this::finish);
        }, "catphone-shutter").start();
    }
}
