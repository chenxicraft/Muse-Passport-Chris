package ai.muse.passport;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** App updates are independent of the Passport BLE connection. */
final class PassportAppUpdate {
    static final int INSTALL_PERMISSION = 42;
    private final Activity activity;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final long installedBuild;
    final String installedVersion;
    private final long installedBytes;
    record Candidate(PassportUpdates.Release release, String version, List<String> notes) {}
    private Candidate offer, ready;
    private volatile boolean cancelled;
    private boolean closed;
    boolean busy, canCancel;
    String message = "";

    PassportAppUpdate(Activity activity, String server) {
        this.activity = activity;
        try {
            PackageInfo installed = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            installedBuild = version(installed);
            installedVersion = installed.versionName;
            installedBytes = new File(activity.getApplicationInfo().sourceDir).length();
        } catch (PackageManager.NameNotFoundException impossible) {
            throw new IllegalStateException(impossible);
        }
        File record = readyManifest();
        if (record.isFile() && record.length() == PassportUpdates.MANIFEST_SIZE) {
            busy = true;
            worker.execute(() -> {
                try {
                    PassportUpdates.Release found = PassportUpdates.parseApp(PassportUpdates.server(server), Files.readAllBytes(record.toPath()));
                    if (found.build() > installedBuild && PassportUpdateProvider.file(activity, found).length() == found.size()) {
                        PackageInfo cached = activity.getPackageManager().getPackageArchiveInfo(
                                PassportUpdateProvider.file(activity, found).getPath(), 0);
                        post(() -> showReady(found, cached != null ? cached.versionName : null));
                    } else {
                        Files.deleteIfExists(record.toPath());
                        Files.deleteIfExists(PassportUpdateProvider.file(activity, found).toPath());
                    }
                } catch (Exception ignored) { /* Stale cache cannot become an install candidate. */ }
                finally { post(() -> busy = false); }
            });
        }
    }

    String button() {
        return offer != null ? "有新版本" : ready != null ? "安装更新" : "检查更新";
    }

    boolean hasOffer() { return offer != null; }
    boolean hasUpdate() { return offer != null || ready != null; }

    String packageVersion() {
        Candidate next = offer != null ? offer : ready;
        if (next == null) return installedVersion;
        return next.version() != null ? next.version() : "构建 " + next.release().build();
    }

    List<String> releaseNotes() {
        Candidate next = offer != null ? offer : ready;
        return next == null ? Collections.emptyList() : next.notes();
    }

    long packageBytes() {
        Candidate next = offer != null ? offer : ready;
        return next != null ? next.release().size() : installedBytes;
    }

    void act(String server) {
        if (busy || BridgeService.otaBusy) return;
        if (offer != null) download(offer);
        else if (ready != null) install(ready.release());
        else check(server, false);
    }

    void recheck(String server) {
        if (!busy && !BridgeService.otaBusy) check(server, false);
    }

    boolean checkOnEntry(String server) {
        if (busy) return false;
        check(server, true);
        return true;
    }

    void serverChanged() {
        if (busy) return;
        offer = null;
        if (ready == null) message = "";
    }

    Candidate checkServer(String server) throws Exception {
        PassportUpdates.Release release = PassportUpdates.checkApp(PassportUpdates.server(server));
        if (release.build() <= installedBuild) return new Candidate(release, null, Collections.emptyList());
        PassportUpdates.Details details = PassportUpdates.details(release, true);
        return new Candidate(release, details.version(), details.notes());
    }

    void cancel() { if (canCancel) cancelled = true; }

    void close() {
        closed = true;
        cancelled = true;
        worker.shutdownNow();
    }

    private void post(Runnable task) {
        activity.runOnUiThread(() -> { if (!closed && !activity.isFinishing()) task.run(); });
    }

    private void check(String server, boolean automatic) {
        busy = true;
        if (!automatic) message = "正在检查 App 更新…";
        worker.execute(() -> {
            try {
                Candidate found = checkServer(server);
                post(() -> {
                    if (found.release().build() > installedBuild &&
                            (ready == null || found.release().build() > ready.release().build())) {
                        offer = found;
                        message = "";
                    } else {
                        offer = null;
                        if (ready != null && Arrays.equals(found.release().sha256(), ready.release().sha256())) {
                            ready = new Candidate(ready.release(), ready.version(), found.notes());
                        }
                        message = ready != null ? "已下载最新版本" : automatic ? "" : "Muse Passport 已是最新版本";
                    }
                });
            } catch (Exception error) {
                if (!automatic) post(() -> message = "检查 App 更新失败。" + reason(error));
            } finally { post(() -> busy = false); }
        });
    }

    private void download(Candidate target) {
        PassportUpdates.Release release = target.release();
        Candidate previous = ready;
        busy = canCancel = true;
        cancelled = false;
        message = "正在下载 App 更新…";
        worker.execute(() -> {
            File temp = null;
            try {
                File directory = PassportUpdateProvider.directory(activity);
                Files.createDirectories(directory.toPath());
                temp = PassportUpdates.downloadApp(release, directory, () -> cancelled,
                        percent -> post(() -> message = "正在下载 App 更新 · " + percent + "%"));
                if (cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedException();
                PackageInfo candidate = verifyPackage(activity, temp, release);
                if (cancelled) throw new InterruptedException();
                Files.move(temp.toPath(), PassportUpdateProvider.file(activity, release).toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                File stagedManifest = new File(directory, "pending.tmp");
                Files.write(stagedManifest.toPath(), release.manifest());
                Files.move(stagedManifest.toPath(), readyManifest().toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                if (previous != null) PassportUpdateProvider.file(activity, previous.release()).delete();
                post(() -> showReady(release, candidate.versionName, target.notes()));
            } catch (InterruptedException error) {
                post(() -> message = "已取消 App 下载");
            } catch (Exception error) {
                post(() -> message = "无法下载或验证 App 更新。" + reason(error));
            } finally {
                if (temp != null) temp.delete();
                post(() -> { busy = false; canCancel = false; });
            }
        });
    }

    private void showReady(PassportUpdates.Release release, String versionName) {
        showReady(release, versionName, releaseNotes());
    }

    private void showReady(PassportUpdates.Release release, String versionName, List<String> notes) {
        offer = null;
        ready = new Candidate(release, versionName, notes);
        message = versionName != null ? "Muse Passport " + versionName + " 已下载，可以安装" : "App 更新已下载，可以安装";
    }

    void permissionReturned() {
        if (offer == null && ready != null && activity.getPackageManager().canRequestPackageInstalls() && !busy) {
            install(ready.release());
        }
    }

    private void install(PassportUpdates.Release release) {
        if (BridgeService.otaBusy || busy) return;
        busy = true;
        message = "正在验证安装包…";
        worker.execute(() -> {
            try {
                File file = PassportUpdateProvider.file(activity, release);
                verifyDigest(file, release);
                PackageInfo candidate = verifyPackage(activity, file, release);
                post(() -> {
                    busy = false;
                    showReady(release, candidate.versionName);
                    if (!BridgeService.otaBusy) openInstaller(release);
                });
            } catch (Exception error) {
                try { Files.deleteIfExists(readyManifest().toPath()); }
                catch (IOException ignored) { }
                post(() -> {
                    ready = null;
                    offer = null;
                    busy = false;
                    message = "安装包验证失败，请重新检查更新。";
                });
            }
        });
    }

    private File readyManifest() { return new File(PassportUpdateProvider.directory(activity), "ready.bin"); }

    private void openInstaller(PassportUpdates.Release release) {
        PackageManager pm = activity.getPackageManager();
        if (!pm.canRequestPackageInstalls()) {
            new AlertDialog.Builder(activity).setTitle("允许 Muse Passport 安装更新")
                    .setMessage("在安卓系统设置中允许此来源安装应用，返回后继续。")
                    .setNegativeButton("稍后",null).setPositiveButton("前往设置",(dialog, button) -> {
                        try {
                            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + activity.getPackageName()));
                            activity.startActivityForResult(settings, INSTALL_PERMISSION);
                        } catch (android.content.ActivityNotFoundException error) {
                            message = "无法打开安装权限设置";
                        }
                    }).show();
            return;
        }
        Uri uri = PassportUpdateProvider.uri(activity, release);
        Intent intent = new Intent(Intent.ACTION_INSTALL_PACKAGE).setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri("Muse Passport 更新", uri));
        int flags = PackageManager.MATCH_DEFAULT_ONLY | PackageManager.MATCH_SYSTEM_ONLY;
        ResolveInfo installer = pm.resolveActivity(intent, flags);
        if (installer == null || installer.activityInfo == null || !installer.activityInfo.exported
                || activity.getPackageName().equals(installer.activityInfo.packageName)) {
            message = "无法打开系统安装器";
            return;
        }
        intent.setComponent(new ComponentName(installer.activityInfo.packageName, installer.activityInfo.name));
        try { activity.startActivity(intent); }
        catch (android.content.ActivityNotFoundException error) { message = "无法打开系统安装器"; }
    }

    private static void verifyDigest(File file, PassportUpdates.Release release) throws Exception {
        if (!file.isFile() || file.length() != release.size()) throw new IOException("安装包大小无效");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            for (int count; (count = in.read(buffer)) >= 0;) digest.update(buffer, 0, count);
        }
        if (!MessageDigest.isEqual(digest.digest(), release.sha256())) throw new IOException("安装包校验失败");
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo verifyPackage(Context context, File apk, PassportUpdates.Release release) throws Exception {
        PackageManager pm = context.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo candidate = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
        PackageInfo installed = pm.getPackageInfo(context.getPackageName(), flags);
        if (candidate == null || !context.getPackageName().equals(candidate.packageName)
                || version(candidate) != release.build() || version(candidate) <= version(installed)) {
            throw new IOException("安装包的包名或版本不匹配");
        }
        Signature[] current = signers(installed), next = signers(candidate);
        if (current == null || next == null || current.length == 0 || next.length == 0
                || !new HashSet<>(Arrays.asList(current)).equals(new HashSet<>(Arrays.asList(next)))) {
            throw new IOException("安装包签名不匹配");
        }
        return candidate;
    }

    @SuppressWarnings("deprecation")
    private static long version(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }

    @SuppressWarnings("deprecation")
    private static Signature[] signers(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 && info.signingInfo != null
                ? info.signingInfo.getApkContentsSigners() : info.signatures;
    }

    private static String reason(Exception error) {
        String message = error.getMessage();
        if (message != null && message.matches("[\\p{IsHan}。A-Za-z0-9 ·%]{1,90}")) return message;
        return "请检查 服务器地址和网络后重试。";
    }
}
