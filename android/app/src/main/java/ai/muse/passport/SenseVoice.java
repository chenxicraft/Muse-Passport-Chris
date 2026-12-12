package ai.muse.passport;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;

/** The model files are pinned independently of the update server. Inference is local. */
final class SenseVoice {
    static final int RATE = 16000;
    static final int MAX_PCM_BYTES = RATE * 2 * 16;
    private static final String MODEL = "model.int8.onnx";
    private static final String TOKENS = "tokens.txt";
    private static final int MODEL_BYTES = 239_233_841;
    private static final int TOKEN_BYTES = 315_894;
    private static final URI UPSTREAM = URI.create(
            "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/"
                    + "resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/");
    private static final String MODEL_SHA = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51";
    private static final String TOKENS_SHA = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc";
    private static final Pattern TAG = Pattern.compile("<\\|[^|]+\\|>");
    private final OfflineRecognizer engine;

    static boolean installed(File root) {
        return new File(root, MODEL).length() == MODEL_BYTES && new File(root, TOKENS).length() == TOKEN_BYTES;
    }

    SenseVoice(File root) {
        var model = OfflineSenseVoiceModelConfig.builder()
                .setModel(new File(root, MODEL).getAbsolutePath())
                .setLanguage("auto").setInverseTextNormalization(true).build();
        var config = OfflineModelConfig.builder().setSenseVoice(model)
                .setTokens(new File(root, TOKENS).getAbsolutePath())
                .setModelType("sense_voice").setNumThreads(2).setDebug(false).build();
        engine = new OfflineRecognizer(OfflineRecognizerConfig.builder()
                .setFeatureConfig(FeatureConfig.builder().setSampleRate(RATE).setFeatureDim(80).build())
                .setOfflineModelConfig(config).build());
    }

    void close() {
        engine.release();
    }

    String recognize(byte[] pcm) {
        if (pcm.length < RATE / 5) return "";
        float[] audio = new float[pcm.length / 2];
        float last = 0, filtered = 0, peak = 0;
        double energy = 0;
        int activeFrames = 0;
        for (int i = 0; i < audio.length; i++) {
            float sample = (short)((pcm[2 * i] & 255) | (pcm[2 * i + 1] << 8)) / 32768f;
            // 70 Hz one-pole high-pass for microphone DC and low-frequency handling rumble.
            filtered = .973f * (filtered + sample - last);
            last = sample;
            audio[i] = filtered;
            peak = Math.max(peak, Math.abs(filtered));
            energy += filtered * filtered;
            if ((i + 1) % 320 == 0) {
                if (energy >= 320 * .0008 * .0008) activeFrames++;
                energy = 0;
            }
        }
        if (activeFrames < 3) return "";
        if (peak < .32f) {
            float gain = Math.min(3f, .32f / peak);
            for (int i = 0; i < audio.length; i++) audio[i] *= gain;
        }
        OfflineStream stream = engine.createStream();
        try {
            stream.acceptWaveform(audio, RATE);
            engine.decode(stream);
            String text = TAG.matcher(engine.getResult(stream).getText()).replaceAll("").trim();
            return text.codePoints().anyMatch(Character::isLetterOrDigit) ? text : "";
        } finally {
            stream.release();
        }
    }

    static void install(File root, IntConsumer progress) throws Exception {
        File stage = new File(root.getParentFile(), root.getName() + ".partial");
        if (!stage.isDirectory() && !stage.mkdir()) throw new IOException("无法创建模型目录");
        File model = new File(stage, MODEL);
        File tokens = new File(stage, TOKENS);
        try {
            download(UPSTREAM.resolve(MODEL), model, MODEL_BYTES, MODEL_SHA, progress);
            download(UPSTREAM.resolve(TOKENS), tokens, TOKEN_BYTES, TOKENS_SHA, ignored -> {});
            // Each file has a pinned digest. Replacing either entry cannot mix model versions.
            Files.createDirectories(root.toPath());
            for (File file : new File[]{model, tokens}) {
                Files.move(file.toPath(), new File(root, file.getName()).toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            model.delete();
            tokens.delete();
            stage.delete();
        }
    }

    private static HttpURLConnection openModel(URI uri) throws IOException {
        for (int hop = 0; hop < 6; hop++) {
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
                throw new IOException("模型下载需要 HTTPS");
            }
            HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(45000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept-Encoding", "identity");
            boolean streaming = false;
            try {
                int status = connection.getResponseCode();
                if (status == 200) {
                    streaming = true;
                    return connection;
                }
                String location = connection.getHeaderField("Location");
                if (location == null || (status != 301 && status != 302 && status != 303
                        && status != 307 && status != 308)) throw new IOException("上游模型下载失败，HTTP " + status);
                uri = uri.resolve(location);
            } finally {
                if (!streaming) connection.disconnect();
            }
        }
        throw new IOException("上游模型下载重定向次数过多");
    }

    private static void download(URI uri, File file, int size, String sha, IntConsumer progress)
            throws Exception {
        HttpURLConnection connection = openModel(uri);
        try {
            int declared = connection.getContentLength();
            if (declared != -1 && declared != size) throw new IOException("模型长度不符");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            int bytes = 0, percent = -1;
            try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(file)) {
                byte[] buffer = new byte[65536];
                for (int count; (count = in.read(buffer)) != -1;) {
                    bytes += count;
                    if (bytes > size) throw new IOException("模型长度不符");
                    digest.update(buffer, 0, count);
                    out.write(buffer, 0, count);
                    int next = (int)(99L * bytes / size);
                    if (percent != next) {
                        progress.accept(next);
                        percent = next;
                    }
                }
                out.getFD().sync();
            }
            StringBuilder hash = new StringBuilder(64);
            for (byte part : digest.digest()) {
                hash.append(Character.forDigit((part & 255) >>> 4, 16))
                        .append(Character.forDigit(part & 15, 16));
            }
            if (bytes != size || !sha.contentEquals(hash)) throw new IOException("模型校验失败");
        } finally {
            connection.disconnect();
        }
    }
}
