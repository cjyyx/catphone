package com.cjy.catphone;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.telephony.SmsManager;

import org.json.JSONArray;
import org.json.JSONObject;

/** 短信 / 联系人 / 通话记录。provider 查询带取消超时：系统挂起查询时不会把命令线程拖死。 */
public class Sms {

    static Cursor q(Context ctx, Uri uri, String[] proj, String sort, int timeoutMs) {
        final CancellationSignal cs = new CancellationSignal();
        Thread killer = new Thread(() -> {
            try {
                Thread.sleep(timeoutMs);
                cs.cancel();
            } catch (Exception ignored) {
            }
        });
        killer.setDaemon(true);
        killer.start();
        try {
            return ctx.getContentResolver().query(uri, proj, null, null, sort, cs);
        } finally {
            killer.interrupt();
        }
    }

    public static JSONObject list(Context ctx, String box, int limit) throws Exception {
        if (limit <= 0 || limit > 500) limit = 100;
        Uri uri = Uri.parse("content://sms/" + (box == null || box.isEmpty() ? "inbox" : box));
        ContentResolver cr = ctx.getContentResolver();
        Cursor c = q(ctx, uri, null, "date DESC LIMIT " + limit, 5000);
        JSONArray arr = new JSONArray();
        if (c != null) {
            int iAddr = c.getColumnIndex("address");
            int iBody = c.getColumnIndex("body");
            int iDate = c.getColumnIndex("date");
            int iType = c.getColumnIndex("type");
            int iRead = c.getColumnIndex("read");
            int iId = c.getColumnIndex("_id");
            while (c.moveToNext() && arr.length() < limit) {
                JSONObject o = new JSONObject();
                o.put("id", iId >= 0 ? c.getLong(iId) : 0);
                o.put("address", iAddr >= 0 ? nz(c.getString(iAddr)) : "");
                o.put("body", iBody >= 0 ? nz(c.getString(iBody)) : "");
                o.put("date", iDate >= 0 ? c.getLong(iDate) : 0);
                o.put("type", iType >= 0 ? c.getInt(iType) : 0);
                o.put("read", iRead >= 0 ? c.getInt(iRead) : 0);
                arr.put(o);
            }
            c.close();
        }
        return new JSONObject().put("ok", true).put("data", new JSONObject().put("items", arr));
    }

    public static JSONObject send(String to, String text) throws Exception {
        SmsManager sm = SmsManager.getDefault();
        sm.sendTextMessage(to, null, text, null, null);
        return new JSONObject().put("ok", true).put("data", new JSONObject().put("to", to).put("text", text));
    }

    public static JSONObject contacts(Context ctx, int limit) throws Exception {
        if (limit <= 0 || limit > 2000) limit = 500;
        Cursor c = q(ctx, ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER}, null, 5000);
        JSONArray arr = new JSONArray();
        if (c != null) {
            int iName = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
            int iNum = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
            while (c.moveToNext() && arr.length() < limit) {
                JSONObject o = new JSONObject();
                o.put("name", iName >= 0 ? nz(c.getString(iName)) : "");
                o.put("number", iNum >= 0 ? nz(c.getString(iNum)) : "");
                arr.put(o);
            }
            c.close();
        }
        return new JSONObject().put("ok", true).put("data", new JSONObject().put("items", arr));
    }

    public static JSONObject calllog(Context ctx, int limit) throws Exception {
        if (limit <= 0 || limit > 500) limit = 100;
        Cursor c = q(ctx, CallLog.Calls.CONTENT_URI,
                new String[]{"number", "name", "type", "date", "duration"}, "date DESC", 5000);
        JSONArray arr = new JSONArray();
        if (c != null) {
            while (c.moveToNext() && arr.length() < limit) {
                JSONObject o = new JSONObject();
                o.put("number", nz(c.getString(0)));
                o.put("name", nz(c.getString(1)));
                o.put("type", c.getInt(2));
                o.put("date", c.getLong(3));
                o.put("duration", c.getLong(4));
                arr.put(o);
            }
            c.close();
        }
        return new JSONObject().put("ok", true).put("data", new JSONObject().put("items", arr));
    }

    static String nz(String s) {
        return s == null ? "" : s;
    }
}
