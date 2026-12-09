package com.snaix.pikpak;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Synthetic data runs in the test APK's separate UID and does not depend on the app's classpath. */
public class ShareBackupFixtureProvider extends ContentProvider {
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static volatile String first = "initial";

    @Override public boolean onCreate() { return true; }

    public static final class Control extends ShareBackupFixtureProvider {
        @Override public Bundle call(String method, String arg, Bundle extras) {
            Context app = getContext();
            String pkg = app.getPackageName();
            String qa = pkg.substring(0, pkg.lastIndexOf(".test"));
            String[] caller = app.getPackageManager().getPackagesForUid(Binder.getCallingUid());
            if (caller == null || !Arrays.asList(caller).contains(qa)) {
                throw new SecurityException("Only the QA app can control the fixture");
            }
            Uri uri = Uri.parse(arg);
            if (!(pkg + ".share-backup-fixture").equals(uri.getAuthority())) {
                throw new IllegalArgumentException("Wrong fixture authority");
            }
            int grant = READ;
            if ("tree".equals(uri.getPathSegments().get(0))) {
                grant |= Intent.FLAG_GRANT_PREFIX_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
            }
            switch (method) {
                case "grant": app.grantUriPermission(qa, uri, grant); break;
                case "revoke": app.revokeUriPermission(uri, grant); break;
                case "grantOfflineDestination":
                case "revokeOfflineDestination":
                    if (uri.getPathSegments().size() != 2 || !"tree".equals(uri.getPathSegments().get(0))
                            || !uri.getLastPathSegment().matches("offline-followup-[0-9a-f-]{36}")) {
                        throw new IllegalArgumentException("Wrong offline fixture tree");
                    }
                    int destination = grant | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                    if ("grantOfflineDestination".equals(method)) app.grantUriPermission(qa, uri, destination);
                    else app.revokeUriPermission(uri, destination);
                    break;
                case "replace": first = extras.getString("text"); break;
                default: throw new IllegalArgumentException("Unknown fixture operation");
            }
            return Bundle.EMPTY;
        }
    }

    private void checkRead(Uri uri) {
        if (getContext().checkUriPermission(uri, Binder.getCallingPid(), Binder.getCallingUid(), READ)
                != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("No fixture read grant");
        }
    }

    private static boolean isFile(String id) { return "first".equals(id) || "second".equals(id) || "offline-clip".equals(id); }
    private static String mime(String id) {
        if ("offline-clip".equals(id)) return "video/mp4";
        return isFile(id) ? "text/plain" : Document.MIME_TYPE_DIR;
    }
    private String body(String id) { return "first".equals(id) ? first : "second"; }
    private int offlineSample() {
        Context app = getContext();
        return app.getResources().getIdentifier("native_playback", "raw", app.getPackageName());
    }
    private Long fileSize(String id) {
        if (!"offline-clip".equals(id)) return (long) body(id).getBytes(StandardCharsets.UTF_8).length;
        try (android.content.res.AssetFileDescriptor clip = getContext().getResources().openRawResourceFd(offlineSample())) {
            return clip.getLength();
        } catch (IOException error) {
            return null;
        }
    }

    @Override public String getType(Uri uri) { return mime(uri.getLastPathSegment()); }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        checkRead(uri);
        String[] columns = projection == null
                ? new String[]{Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE}
                : projection;
        String leaf = uri.getLastPathSegment();
        String[] files = "children".equals(leaf) ? new String[]{"first", "second", "nested"} : new String[]{leaf};
        MatrixCursor cursor = new MatrixCursor(columns);
        for (String id : files) {
            Object[] row = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                switch (columns[i]) {
                    case Document.COLUMN_DOCUMENT_ID: row[i] = id; break;
                    case Document.COLUMN_DISPLAY_NAME:
                        row[i] = "offline-clip".equals(id) ? "fixture.mp4" : isFile(id) ? "fixture-" + id + ".txt" : "Fixture folder";
                        break;
                    case Document.COLUMN_MIME_TYPE: row[i] = mime(id); break;
                    case Document.COLUMN_SIZE: row[i] = fileSize(id); break;
                    default: break;
                }
            }
            cursor.addRow(row);
        }
        return cursor;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        checkRead(uri);
        String id = uri.getLastPathSegment();
        if (!"r".equals(mode) || !isFile(id)) throw new FileNotFoundException();
        File file = null;
        try {
            file = File.createTempFile("share-backup-fixture", ".part", getContext().getCacheDir());
            try (FileOutputStream output = new FileOutputStream(file)) {
                if ("offline-clip".equals(id)) {
                    try (java.io.InputStream clip = getContext().getResources().openRawResource(offlineSample())) {
                        byte[] bytes = new byte[4096];
                        for (int size; (size = clip.read(bytes)) != -1;) output.write(bytes, 0, size);
                    }
                } else output.write(body(id).getBytes(StandardCharsets.UTF_8));
            }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (IOException error) {
            throw new FileNotFoundException(error.getMessage());
        } finally {
            if (file != null) file.delete();
        }
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
