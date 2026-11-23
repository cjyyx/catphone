package com.cjy.catphone;

import android.content.Context;

import java.io.InputStream;
import java.io.OutputStream;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import okhttp3.OkHttpClient;

/**
 * 唯一的网络客户端：OkHttp + 只信打包进来那张自签证书（pinning）。
 * WebSocket 连接从这里拿 client；读超时不设限（有 ping/pong 保活）。
 */
public class Http {
    private static OkHttpClient BASE;

    public static synchronized OkHttpClient client(Context c) throws Exception {
        if (BASE != null) return BASE;
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        InputStream in = c.getAssets().open("catphone_ca.pem");
        Certificate ca = cf.generateCertificate(in);
        in.close();
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setCertificateEntry("catphone", ca);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        final X509TrustManager tm = (X509TrustManager) tmf.getTrustManagers()[0];
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, tmf.getTrustManagers(), null);
        BASE = new OkHttpClient.Builder()
                .sslSocketFactory(ssl.getSocketFactory(), tm)
                .hostnameVerifier(new HostnameVerifier() {
                    public boolean verify(String host, SSLSession s) {
                        // 证书已 pin，校网 DHCP 会换 IP，不校 hostname
                        return true;
                    }
                })
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .pingInterval(30, TimeUnit.SECONDS)   // 保活；断线会立刻触发 onFailure
                .retryOnConnectionFailure(true)
                .build();
        return BASE;
    }

    public static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    public static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[131072];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }
}
