package com.cjy.catphone;

import android.app.admin.DeviceAdminReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

/**
 * 设备管理器：唯一用途是拿到 force-lock 能力，让 App 能自己锁屏。
 *
 * 只声明 force-lock 一条策略（见 res/xml/device_admin.xml）——
 * 不碰密码规则、不清数据、不改锁屏，所以授权后系统只给「锁屏」这一项。
 * 没授权时 DevicePolicyManager.lockNow() 会直接 SecurityException，定时锁形同虚设。
 */
public class LockAdmin extends DeviceAdminReceiver {

    static ComponentName cn(Context c) {
        return new ComponentName(c, LockAdmin.class);
    }

    /** 用户在设置里点「停用/取消激活」时弹的确认文案，说清后果 */
    @Override
    public CharSequence onDisableRequested(Context c, Intent i) {
        return "关掉设备管理器之后，「定时锁定」就没法锁屏了（时段内也不会再锁）。确定要关吗？";
    }
}
