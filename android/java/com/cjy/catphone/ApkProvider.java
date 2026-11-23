package com.cjy.catphone;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/** 只用来把 APK 以 content:// 交给系统安装器（file:// 在 targetSdk 24+ 会抛异常）。 */
public class ApkProvider extends ContentProvider {
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String path = uri.getQueryParameter("p");
        if (path == null) throw new FileNotFoundException("missing p");
        File f = new File(path);
        if (!f.isFile()) throw new FileNotFoundException(path);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    public Cursor query(Uri u, String[] a, String s, String[] b, String o) {
        return null;
    }

    public String getType(Uri u) {
        return "application/vnd.android.package-archive";
    }

    public Uri insert(Uri u, ContentValues v) {
        return null;
    }

    public int delete(Uri u, String s, String[] a) {
        return 0;
    }

    public int update(Uri u, ContentValues v, String s, String[] a) {
        return 0;
    }
}
