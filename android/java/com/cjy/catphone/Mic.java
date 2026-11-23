package com.cjy.catphone;

import android.media.MediaRecorder;

import java.io.File;

/** 后台录音（AAC/m4a）。需要 RECORD_AUDIO 权限 + 前台服务带 microphone 类型。 */
public class Mic {
    public static File record(File out, int seconds) throws Exception {
        if (seconds < 1) seconds = 1;
        if (seconds > 600) seconds = 600;
        File p = out.getParentFile();
        if (p != null && !p.exists()) p.mkdirs();
        MediaRecorder mr = new MediaRecorder();
        try {
            mr.setAudioSource(MediaRecorder.AudioSource.MIC);
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            mr.setAudioEncodingBitRate(128000);
            mr.setAudioSamplingRate(44100);
            mr.setOutputFile(out.getAbsolutePath());
            mr.prepare();
            mr.start();
            Thread.sleep(seconds * 1000L);
            mr.stop();
        } finally {
            try {
                mr.release();
            } catch (Exception ignored) {
            }
        }
        return out;
    }
}
