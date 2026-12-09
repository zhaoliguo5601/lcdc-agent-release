package com.lcdc.agent;

import android.content.Context;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.speech.tts.TextToSpeech;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** 语音出口：系统 TTS 播报 + 麦克风录音 */
public class AudioUtil {
    static final String TAG = "LcdcAudio";

    private static TextToSpeech sTts;
    private static volatile boolean sReady = false;
    private static volatile String sErr = "";

    static synchronized TextToSpeech tts(final Context c) {
        if (sTts == null) {
            sReady = false;
            sErr = "";
            sTts = new TextToSpeech(c.getApplicationContext(), new TextToSpeech.OnInitListener() {
                @Override public void onInit(int status) {
                    if (status == TextToSpeech.SUCCESS) {
                        try {
                            int r = sTts.setLanguage(Locale.CHINA);
                            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                                sErr = "no_zh_lang";
                            }
                            sTts.setSpeechRate(1.0f);
                        } catch (Throwable t) {
                            sErr = "lang:" + t.getMessage();
                        }
                        sReady = true;
                    } else {
                        sErr = "init_fail:" + status;
                    }
                }
            });
        }
        return sTts;
    }

    /** 播报文本；vol 0-100 为媒体音量百分比，<=0 则不动音量 */
    public static Map<String, Object> say(Context c, String text, int vol) throws Exception {
        Map<String, Object> r = new HashMap<String, Object>();
        if (text == null || text.trim().isEmpty()) throw new Exception("text 为空");
        TextToSpeech t = tts(c);
        long t0 = System.currentTimeMillis();
        while (!sReady && System.currentTimeMillis() - t0 < 4000) Thread.sleep(50);
        if (!sReady) throw new Exception("TTS 未就绪 " + sErr);
        r.put("engine_lang", sErr.isEmpty() ? "zh-CN" : sErr);

        if (vol > 0) {
            try {
                AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int target = Math.max(1, Math.round(max * Math.min(100, vol) / 100f));
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
                r.put("volume", target + "/" + max);
            } catch (Throwable ignored) { }
        }

        String utt = "u" + System.currentTimeMillis();
        int st = t.speak(text, TextToSpeech.QUEUE_FLUSH, null, utt);
        r.put("queued", st == TextToSpeech.SUCCESS);
        r.put("len", text.length());
        r.put("init_ms", System.currentTimeMillis() - t0);
        return r;
    }

    private static MediaPlayer sMp;

    /** 播放外部音频（云端 TTS 合成好的 mp3/m4a），直接喂字节，不依赖系统引擎 */
    public static Map<String, Object> play(Context c, byte[] data, String ext, int vol) throws Exception {
        if (data == null || data.length < 100) throw new Exception("音频数据为空");
        stopPlayback();
        File dir = c.getFilesDir();
        if (dir == null) dir = c.getCacheDir();
        final File f = new File(dir, "say-" + System.currentTimeMillis() + "." + (ext.isEmpty() ? "mp3" : ext));
        FileOutputStream out = new FileOutputStream(f);
        try { out.write(data); } finally { out.flush(); out.close(); }
        MediaPlayer mp = new MediaPlayer();
        try {
            mp.setDataSource(f.getAbsolutePath());
            mp.prepare();
        } catch (Throwable e) {
            try { mp.release(); } catch (Throwable ignored) { }
            try { f.delete(); } catch (Throwable ignored) { }
            throw new Exception("play fail: " + e.getMessage());
        }
        int dur = 0;
        try { dur = mp.getDuration(); } catch (Throwable ignored) { }
        if (vol > 0) {
            try {
                AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                am.setStreamVolume(AudioManager.STREAM_MUSIC,
                        Math.max(1, Math.round(max * Math.min(100, vol) / 100f)), 0);
            } catch (Throwable ignored) { }
        }
        sMp = mp;
        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer m) {
                try { m.release(); } catch (Throwable ignored) { }
                try { f.delete(); } catch (Throwable ignored) { }
                if (sMp == m) sMp = null;
            }
        });
        mp.start();
        Map<String, Object> r = new HashMap<String, Object>();
        r.put("duration_ms", dur);
        r.put("bytes", data.length);
        r.put("playing", true);
        return r;
    }

    public static void stopPlayback() {
        if (sMp != null) {
            try { sMp.stop(); } catch (Throwable ignored) { }
            try { sMp.release(); } catch (Throwable ignored) { }
            sMp = null;
        }
    }

    public static boolean isPlaying() {
        try { return sMp != null && sMp.isPlaying(); } catch (Throwable e) { return false; }
    }

    public static Map<String, Object> state(Context c) {        Map<String, Object> r = new HashMap<String, Object>();
        r.put("ready", sReady);
        r.put("speaking", sTts != null && sReady && sTts.isSpeaking());
        if (!sErr.isEmpty()) r.put("err", sErr);
        return r;
    }

    public static void stop(Context c) {
        try { if (sTts != null) sTts.stop(); } catch (Throwable ignored) { }
    }

    /** 录 ms 毫秒；voice=true 用 VOICE_RECOGNITION 源（关闭降噪，适合拾取外放合成音） */
    public static File record(Context c, int ms, boolean voice) throws Exception {
        if (ms < 500) ms = 500;
        if (ms > 60000) ms = 60000;
        File dir = c.getFilesDir();
        if (dir == null) dir = c.getCacheDir();
        final File f = new File(dir, "rec-" + System.currentTimeMillis() + ".m4a");
        MediaRecorder rec = new MediaRecorder();
        try {
            rec.setAudioSource(voice
                    ? MediaRecorder.AudioSource.VOICE_RECOGNITION
                    : MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setAudioSamplingRate(16000);
            rec.setAudioEncodingBitRate(32000);
            rec.setAudioChannels(1);
            rec.setOutputFile(f.getAbsolutePath());
            rec.prepare();
            rec.start();
            Thread.sleep(ms);
            try {
                rec.stop();
            } catch (Throwable stopErr) {
                Log.w(TAG, "stop: " + stopErr.getMessage());
            }
        } catch (Throwable e) {
            Log.e(TAG, "record fail", e);
            throw new Exception("record fail: " + e.getMessage());
        } finally {
            try { rec.release(); } catch (Throwable ignored) { }
        }
        if (!f.exists() || f.length() < 100) throw new Exception("录音文件为空");
        return f;
    }

    public static void release() {
        try { if (sTts != null) { sTts.stop(); sTts.shutdown(); } } catch (Throwable ignored) { }
        sTts = null;
        sReady = false;
    }
}
