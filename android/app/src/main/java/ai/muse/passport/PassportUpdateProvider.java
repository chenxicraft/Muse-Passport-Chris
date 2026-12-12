package ai.muse.passport;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

/** Grants the system installer read access to a single content-addressed APK. */
public final class PassportUpdateProvider extends ContentProvider {
    static File directory(Context context) { return new File(context.getCacheDir(), "passport-app-update"); }
    static File file(Context context, PassportUpdates.Release release) {
        return new File(directory(context), PassportUpdates.hex(release.sha256()) + ".apk");
    }
    static Uri uri(Context context, PassportUpdates.Release release) {
        return new Uri.Builder().scheme("content").authority(context.getPackageName() + ".updates")
                .appendPath("apk").appendPath(file(context, release).getName()).build();
    }

    private File resolve(Uri uri) {
        Context context = getContext();
        List<String> path = uri.getPathSegments();
        if (context == null || !(context.getPackageName() + ".updates").equals(uri.getAuthority())
                || path.size() != 2 || !"apk".equals(path.get(0)) || !path.get(1).matches("[a-f0-9]{64}\\.apk")) {
            throw new IllegalArgumentException("Invalid Passport update URI");
        }
        return new File(directory(context), path.get(1));
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { resolve(uri); return "application/vnd.android.package-archive"; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only");
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] columns, String selection, String[] args, String sort) {
        File apk = resolve(uri);
        String[] requested = columns != null ? columns : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(requested, 1);
        if (apk.isFile()) {
            Object[] values = new Object[requested.length];
            for (int i = 0; i < values.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(requested[i])) values[i] = "Muse Passport.apk";
                else if (OpenableColumns.SIZE.equals(requested[i])) values[i] = apk.length();
            }
            cursor.addRow(values);
        }
        return cursor;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
}
