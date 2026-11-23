package com.cjy.catphone;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;

/**
 * 无障碍服务，唯一用途是**保活**：让连接服务在用户划掉 App / 系统回收之后还能自己回来。
 *
 * 为什么它能做到：无障碍服务是系统长期绑定的组件，ROM 对它的清理远比普通后台进程宽容，
 * 而且授权状态记在系统设置里（`enabled_accessibility_services`），进程被杀了系统会重新绑定它。
 *
 * 只做两件事，不读屏幕内容（配置里 canRetrieveWindowContent=false）：
 *   1) onServiceConnected → 起来就把连接服务拉起来
 *   2) onAccessibilityEvent → 节流后自检，连接服务没了就拉起
 *
 * 节流是必须的：无障碍事件（窗口切换）一天能来上千次，每次都 try startForegroundService
 * 既费电也可能被系统判定滥用。
 */
public class KeepAlive extends AccessibilityService {

    /** 事件驱动自检的最小间隔：60 秒内的多次窗口切换只查一次 */
    private static final long CHECK_GAP_MS = 60_000L;

    private long lastCheck = 0;

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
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
