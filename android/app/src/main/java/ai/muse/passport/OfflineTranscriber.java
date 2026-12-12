package ai.muse.passport;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.util.Log;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import java.io.*;
import java.util.*;

/** Receives Passport PCM directly; never opens the phone microphone. */
public final class OfflineTranscriber {
    private static OfflineTranscriber instance;
    public static synchronized OfflineTranscriber get(Context context){
        if(instance==null)instance=new OfflineTranscriber(context);
        return instance;
    }
    private final Context context;
    private final File senseVoiceRoot;
    private final SharedPreferences preferences;
    private SenseVoice senseVoice;
    private volatile boolean preferHighAccuracy;
    private volatile boolean senseVoiceFailed;
    private boolean reloadSenseVoice;
    private volatile boolean downloading;
    private volatile String modelStatus = "";
    private Model model;
    private final Map<Integer,Turn> turns=new HashMap<>();
    private static final class Turn {
        Recognizer recognizer;
        ByteArrayOutputStream audio;
        final StringBuilder text=new StringBuilder();
        Turn(Recognizer recognizer) {
            this.recognizer = recognizer;
            if (recognizer == null) audio = new ByteArrayOutputStream(32768);
        }
        void feed(byte[] pcm) throws Exception {
            if (recognizer.acceptWaveForm(pcm, pcm.length)) append(recognizer.getResult());
        }
        void close() {
            if (recognizer != null) recognizer.close();
        }
        void append(String json) throws Exception {
            String part=new JSONObject(json).optString("text").trim();
            if(!part.isEmpty())text.append(part);
        }
    }
    public OfflineTranscriber(Context context) {
        this.context = context.getApplicationContext();
        senseVoiceRoot = new File(this.context.getFilesDir(), "sensevoice-int8-c71f0ce0");
        preferences = this.context.getSharedPreferences("speech_model", Context.MODE_PRIVATE);
        preferHighAccuracy = preferences.getBoolean("prefer_high_accuracy", true);
    }

    boolean downloading() { return downloading; }
    boolean highAccuracyInstalled() { return SenseVoice.installed(senseVoiceRoot); }
    boolean usesHighAccuracy() { return preferHighAccuracy && !senseVoiceFailed && highAccuracyInstalled(); }
    String modelStatus() { return modelStatus; }

    void selectHighAccuracy(boolean enabled) {
        preferHighAccuracy = enabled;
        preferences.edit().putBoolean("prefer_high_accuracy", enabled).apply();
        if (enabled) senseVoiceFailed = false;
        if (!downloading) modelStatus = "";
    }

    void reportUnavailable(Exception error) {
        Log.w("PassportASR", "Offline speech model unavailable", error);
        modelStatus = "中文识别模型加载失败，请重启应用重试";
    }

    synchronized void downloadModel() {
        if (downloading) return;
        downloading = true;
        modelStatus = "正在连接上游模型仓库…";
        Thread installer = new Thread(() -> {
            try {
                SenseVoice.install(senseVoiceRoot,
                        progress -> modelStatus = "正在下载高精度离线模型 " + progress + "%");
                synchronized (this) {
                    senseVoiceFailed = false;
                    reloadSenseVoice = true;
                    modelStatus = "";
                }
            } catch (Exception e) {
                Log.w("PassportASR", "Model download failed", e);
                modelStatus = "模型下载失败，请检查网络和手机存储空间后重试";
            } finally {
                downloading = false;
            }
        }, "passport-asr-download");
        installer.start();
    }

    public synchronized void prepare() throws IOException {
        if (!turns.isEmpty()) return;
        if (senseVoice != null && (!preferHighAccuracy || reloadSenseVoice)) {
            senseVoice.close();
            senseVoice = null;
        }
        reloadSenseVoice = false;
        if (senseVoice != null) return;
        if (usesHighAccuracy()) {
            try {
                senseVoice = new SenseVoice(senseVoiceRoot);
                return;
            } catch (LinkageError | RuntimeException e) {
                failSenseVoice(e);
            }
        }
        prepareVosk();
    }

    private void failSenseVoice(Throwable e) {
        Log.w("PassportASR", "SenseVoice unavailable", e);
        senseVoiceFailed = true;
        if (!downloading) modelStatus = "高精度模型加载失败，已回到基础离线识别";
        if (senseVoice != null) senseVoice.close();
        senseVoice = null;
    }

    private void prepareVosk() throws IOException {
        if(model!=null)return;
        File root=new File(context.getFilesDir(),"asr-cn-0.22");
        File ready=new File(root,".ready");
        if(!ready.isFile()){
            copy(context.getAssets(),"asr-cn",root);
            try(FileOutputStream out=new FileOutputStream(ready)){out.write(1);}
        }
        model=new Model(root.getAbsolutePath());
    }
    private static void copy(AssetManager assets,String from,File to) throws IOException {
        String[] children=assets.list(from);
        if(children!=null && children.length>0){
            if(!to.isDirectory() && !to.mkdirs())throw new IOException("ASR storage unavailable");
            for(String child:children)copy(assets,from+"/"+child,new File(to,child));
        }else{
            try(InputStream in=assets.open(from);OutputStream out=new FileOutputStream(to)){
                byte[] buffer=new byte[32768];int n;
                while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
            }
        }
    }
    public synchronized void begin(int id) throws IOException {
        cancel(id);
        if(!turns.isEmpty())throw new IOException("Recording already active");
        prepare();
        turns.put(id, new Turn(senseVoice == null ? new Recognizer(model, SenseVoice.RATE) : null));
    }
    public synchronized void feed(int id,byte[] pcm) throws Exception {
        Turn turn=turns.get(id);
        if(turn==null)throw new IOException("Recording ended");
        if(pcm.length%2!=0)throw new IOException("Invalid PCM");
        if (turn.audio != null) {
            if (pcm.length <= SenseVoice.MAX_PCM_BYTES - turn.audio.size()) {
                turn.audio.write(pcm, 0, pcm.length);
                return;
            }
            // Preserve compatibility with longer notes from older senders.
            switchToVosk(turn, turn.audio.toByteArray());
        }
        turn.feed(pcm);
    }

    private void switchToVosk(Turn turn, byte[] pcm) throws Exception {
        prepareVosk();
        turn.recognizer = new Recognizer(model, SenseVoice.RATE);
        turn.audio = null;
        turn.feed(pcm);
    }
    public synchronized String finish(int id) throws Exception {
        Turn turn=turns.remove(id);
        if(turn==null)throw new IOException("Recording ended");
        try{
            String text = null;
            if (turn.audio != null) {
                byte[] pcm = turn.audio.toByteArray();
                try {
                    text = senseVoice.recognize(pcm);
                } catch (LinkageError | RuntimeException e) {
                    failSenseVoice(e);
                    switchToVosk(turn, pcm);
                }
            }
            if (text == null) {
                turn.append(turn.recognizer.getFinalResult());
                text = turn.text.toString().replaceAll("(?<=[\\p{IsHan}]) +(?=[\\p{IsHan}])", "").trim();
            }
            return text;
        }finally{turn.close();}
    }
    public synchronized void cancel(int id){Turn turn=turns.remove(id);if(turn!=null)turn.close();}
    public synchronized void cancelAll(){for(Turn turn:turns.values())turn.close();turns.clear();}
}
