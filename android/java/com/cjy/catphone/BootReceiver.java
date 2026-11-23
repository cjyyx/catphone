package com.cjy.catphone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * 开机自启：把常驻连接服务拉起来。
 *
 * 之前只有 RECEIVE_BOOT_COMPLETED 权限、没有接收器，等于「声明了却没人接」——
 * 重启手机后 App 不会自己连回来，只能手动点开一次。
 *
 * 注意边界：这只覆盖「开机」。用户从最近任务把 App 划掉、或者在设置里「强行停止」，
 * 系统不会因为它重建服务（用户主动移除不算系统回收，START_STICKY 也不管这个），
 * 那种情况只能靠把卡片下拉加锁、或下次手动打开。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context c, Intent i) {
        if (i == null || i.getAction() == null) return;
        String a = i.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(a)
                && !"android.intent.action.HTC.QUICKBOOT_POWERON".equals(a)) {
            return;
        }
        try {
            Intent s = new Intent(c, AgentService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(s);
            else c.startService(s);
        } catch (Throwable ignored) {
            // 某些 ROM 在开机广播里禁止起前台服务，静默失败即可（用户打开 App 仍会连）
        }
    }
}
