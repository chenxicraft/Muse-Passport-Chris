package ai.muse.passport;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/** Signed, content-addressed releases. Neither the 服务器 nor the phone can alter a release. */
final class PassportUpdates {
    static final String DEFAULT_SERVER = BuildConfig.PASSPORT_UPDATE_SERVER;
    static final int MAX_IMAGE = 0x3e0000;
    static final int MAX_APK = 160_000_000;
    static final int MANIFEST_SIZE = 112;
    private static final String RELEASE_PUBLIC_KEY = BuildConfig.PASSPORT_RELEASE_PUBLIC_KEY;
    record Release(URI server, int build, int size, byte[] sha256, byte[] manifest) {}

    record Details(String version, List<String> notes) {}
    private static final Details NO_DETAILS = new Details(null, Collections.emptyList());

    /** Display metadata must name the exact verified package. Installation uses only the signed manifest. */
    static Details details(Release release, boolean app) {
        HttpURLConnection connection = null;
        try {
            connection = open(release.server().resolve(app ? "android/latest.json" : "latest.json"));
            byte[] bytes = new byte[8193];
            int used = 0;
            try (InputStream in = connection.getInputStream()) {
                while (used < bytes.length) {
                    int count = in.read(bytes, used, bytes.length - used);
                    if (count < 0) break;
                    used += count;
                }
            }
            if (used == bytes.length) return NO_DETAILS;
            JSONObject json = new JSONObject(new String(bytes, 0, used, StandardCharsets.UTF_8));
            if (json.optInt(app ? "versionCode" : "build") != release.build()
                    || json.optInt("size") != release.size()
                    || !hex(release.sha256()).equals(json.optString("sha256"))) return NO_DETAILS;
            String version = json.optString("version");
            if (version.length() > 28 || !version.matches("[0-9]+(?:\\.[0-9]+){1,3}(?:-[0-9A-Za-z.-]+)?")) {
                version = null;
            }
            JSONArray entries = json.optJSONArray("notes");
            List<String> notes = new ArrayList<>();
            for (int i = 0; entries != null && i < Math.min(8, entries.length()); i++) {
                if (entries.opt(i) instanceof String line) {
                    line = line.replaceAll("[\\p{Cc}\\p{Cf}]", " ").trim();
                    if (!line.isEmpty() && line.length() <= 180) notes.add(line);
                }
            }
            return new Details(version, Collections.unmodifiableList(notes));
        } catch (Exception ignored) {
            return NO_DETAILS;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    static URI server(String value) {
        String text = value.trim();
        URI uri = URI.create(text.endsWith("/") ? text : text + "/");
        String host = uri.getHost();
        if (host == null || uri.getUserInfo() != null || uri.getFragment() != null || uri.getQuery() != null
                || !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("请使用可访问的 HTTPS 地址");
        }
        return uri;
    }

    static Release check(URI server) throws Exception {
        return parse(server, downloadManifest(server.resolve("latest.bin")));
    }

    static Release checkApp(URI server) throws Exception {
        return parseApp(server, downloadManifest(server.resolve("android/latest.bin")));
    }

    private static byte[] downloadManifest(URI uri) throws Exception {
        byte[] data;
        HttpURLConnection connection = open(uri);
        try (InputStream in = connection.getInputStream()) {
            byte[] read = new byte[MANIFEST_SIZE + 1];
            int used = 0;
            while (used < read.length) {
                int n = in.read(read, used, read.length - used);
                if (n < 0) break;
                used += n;
            }
            if (used != MANIFEST_SIZE) throw new IOException("更新清单长度不正确");
            data = Arrays.copyOf(read, used);
        } finally {
            connection.disconnect();
        }
        return data;
    }

    static Release parse(URI server, byte[] data) throws Exception {
        return parse(server, data, "PASSOTA1", MAX_IMAGE);
    }

    static Release parseApp(URI server, byte[] data) throws Exception {
        return parse(server, data, "PASSPAK1", MAX_APK);
    }

    private static Release parse(URI server, byte[] data, String product, int limit) throws Exception {
        byte[] magic = product.getBytes(StandardCharsets.US_ASCII);
        if (data.length != MANIFEST_SIZE || !Arrays.equals(magic, Arrays.copyOf(data, 8))) {
            throw new IOException("更新清单格式不正确");
        }
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initVerify(KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(
                Base64.getDecoder().decode(RELEASE_PUBLIC_KEY))));
        signature.update(data, 0, 48);
        if (!signature.verify(der(Arrays.copyOfRange(data, 48, 80), Arrays.copyOfRange(data, 80, 112)))) {
            throw new IOException("更新清单签名无效");
        }
        ByteBuffer fields = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int build = fields.getInt(8), size = fields.getInt(12);
        if (build <= 0 || build > 999999999 || size < 4096 || size > limit) {
            throw new IOException("更新版本或大小不正确");
        }
        return new Release(server, build, size, Arrays.copyOfRange(data, 16, 48), data.clone());
    }

    static File download(Release release, File cache, BooleanSupplier cancelled, IntConsumer progress) throws Exception {
        return download(release, cache, "images/", ".bin", cancelled, progress);
    }

    static File downloadApp(Release release, File cache, BooleanSupplier cancelled, IntConsumer progress) throws Exception {
        return download(release, cache, "android/", ".apk", cancelled, progress);
    }

    private static File download(Release release, File cache, String directory, String suffix,
                                 BooleanSupplier cancelled, IntConsumer progress) throws Exception {
        File image = File.createTempFile("passport-update-", suffix, cache);
        HttpURLConnection connection = null;
        boolean valid = false;
        try {
            connection = open(release.server().resolve(directory + hex(release.sha256()) + suffix));
            long size = connection.getContentLengthLong();
            if (size >= 0 && size != release.size()) throw new IOException("更新文件大小不正确");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(image)) {
                byte[] data = new byte[8192];
                int offset = 0;
                int lastPercent = -1;
                for (;;) {
                    if (cancelled.getAsBoolean()) throw new InterruptedException();
                    int count = in.read(data);
                    if (count < 0) break;
                    offset += count;
                    if (offset > release.size()) throw new IOException("更新文件过长");
                    digest.update(data, 0, count);
                    out.write(data, 0, count);
                    int percent = (int) (offset * 100L / release.size());
                    if (percent != lastPercent) { progress.accept(percent); lastPercent = percent; }
                }
                if (offset != release.size() || !MessageDigest.isEqual(digest.digest(), release.sha256())) {
                    throw new IOException("下载文件校验失败");
                }
                out.getFD().sync();
            }
            valid = true;
            return image;
        } finally {
            if (connection != null) connection.disconnect();
            if (!valid) image.delete();
        }
    }

    static HttpURLConnection open(URI uri) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("Accept-Encoding", "identity");
        int status = connection.getResponseCode();
        if (status != 200) {
            connection.disconnect();
            if (status == 502) throw new IOException("更新服务器暂时无法响应。请稍后重新检查。");
            throw new IOException("更新服务器返回 HTTP " + status);
        }
        return connection;
    }

    private static byte[] der(byte[] r, byte[] s) {
        r = new BigInteger(1, r).toByteArray();
        s = new BigInteger(1, s).toByteArray();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.write(0x30);
        output.write(4 + r.length + s.length);
        output.write(2);
        output.write(r.length);
        output.write(r, 0, r.length);
        output.write(2);
        output.write(s.length);
        output.write(s, 0, s.length);
        return output.toByteArray();
    }

    static String hex(byte[] bytes) {
        final char[] hex = "0123456789abcdef".toCharArray();
        char[] result = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            result[i * 2] = hex[(bytes[i] & 255) >>> 4];
            result[i * 2 + 1] = hex[bytes[i] & 15];
        }
        return new String(result);
    }
}
