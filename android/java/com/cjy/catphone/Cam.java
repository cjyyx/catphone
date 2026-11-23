package com.cjy.catphone;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 后台拍照（Camera2，无预览）。需要 CAMERA 权限 + 前台服务带 camera 类型。 */
public class Cam {

    // 复用同一个相机线程：每次拍照都新建 HandlerThread 会泄漏（实测 8 次拍照漏 8 个线程）
    private static HandlerThread HT;
    private static Handler H;

    private static synchronized Handler handler() {
        if (H == null) {
            HT = new HandlerThread("catphone-cam");
            HT.start();
            H = new Handler(HT.getLooper());
        }
        return H;
    }

    public static File shoot(Context ctx, boolean front, File out) throws Exception {
        CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        int want = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        String id = null;
        CameraCharacteristics chars = null;
        for (String cid : cm.getCameraIdList()) {
            CameraCharacteristics ch = cm.getCameraCharacteristics(cid);
            Integer f = ch.get(CameraCharacteristics.LENS_FACING);
            if (f != null && f == want) {
                id = cid;
                chars = ch;
                break;
            }
        }
        if (id == null) throw new Exception("这台手机没有" + (front ? "前" : "后") + "摄像头");

        Size size = pickSize(chars);
        final Handler h = handler();
        final ImageReader reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.JPEG, 1);
        final CountDownLatch done = new CountDownLatch(1);
        final File[] produced = new File[1];
        final Exception[] failure = new Exception[1];
        final CameraDevice[] dev = new CameraDevice[1];

        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            public void onImageAvailable(ImageReader r) {
                try {
                    Image img = r.acquireNextImage();
                    ByteBuffer buf = img.getPlanes()[0].getBuffer();
                    byte[] b = new byte[buf.remaining()];
                    buf.get(b);
                    img.close();
                    File p = out.getParentFile();
                    if (p != null && !p.exists()) p.mkdirs();
                    FileOutputStream o = new FileOutputStream(out);
                    o.write(b);
                    o.close();
                    produced[0] = out;
                } catch (Exception e) {
                    failure[0] = e;
                } finally {
                    done.countDown();
                }
            }
        }, h);

        cm.openCamera(id, new CameraDevice.StateCallback() {
            public void onOpened(CameraDevice camera) {
                dev[0] = camera;
                try {
                    CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                    b.addTarget(reader.getSurface());
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                    camera.createCaptureSession(Collections.singletonList(reader.getSurface()),
                            new CameraCaptureSession.StateCallback() {
                                public void onConfigured(CameraCaptureSession s) {
                                    try {
                                        s.capture(b.build(), null, h);
                                    } catch (Exception e) {
                                        failure[0] = e;
                                        done.countDown();
                                    }
                                }

                                public void onConfigureFailed(CameraCaptureSession s) {
                                    failure[0] = new Exception("capture session 配置失败");
                                    done.countDown();
                                }
                            }, h);
                } catch (Exception e) {
                    failure[0] = e;
                    done.countDown();
                }
            }

            public void onDisconnected(CameraDevice camera) {
                camera.close();
            }

            public void onError(CameraDevice camera, int error) {
                failure[0] = new Exception("相机错误码 " + error);
                camera.close();
                done.countDown();
            }
        }, h);

        boolean finished = done.await(15, TimeUnit.SECONDS);
        try {
            if (dev[0] != null) dev[0].close();
        } catch (Exception ignored) {
        }
        try {
            reader.close();
        } catch (Exception ignored) {
        }
        if (!finished) throw new Exception("拍照超时（后台用相机被系统拦？检查相机权限）");
        if (failure[0] != null) throw failure[0];
        if (produced[0] == null) throw new Exception("没拿到图像数据");
        return produced[0];
    }

    static Size pickSize(CameraCharacteristics ch) {
        try {
            android.hardware.camera2.params.StreamConfigurationMap map =
                    ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) {
                Size[] sizes = map.getOutputSizes(ImageFormat.JPEG);
                if (sizes != null && sizes.length > 0) {
                    Size best = sizes[0];
                    long bestDiff = Long.MAX_VALUE;
                    for (Size s : sizes) {
                        long diff = Math.abs((long) s.getWidth() * s.getHeight() - 1920L * 1080L);
                        if (diff < bestDiff) {
                            bestDiff = diff;
                            best = s;
                        }
                    }
                    return best;
                }
            }
        } catch (Exception ignored) {
        }
        return new Size(1280, 720);
    }
}
