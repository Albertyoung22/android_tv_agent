package com.relaybell.mbcast;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 輕量原生 ContentProvider，提供下載之 OTA 更新 APK 給 Android 7~14 系統套件安裝程式讀取
 * 嚴格依照呼叫端傳入之 projection 欄位回傳，避免 Android 11~14 PackageInstaller 拒絕解析
 */
public class ApkFileProvider extends ContentProvider {

    public static final String AUTHORITY = "com.relaybell.mbcast.apkprovider";
    public static final String UPDATE_FILE_NAME = "Mbcast_TV_Agent_update.apk";
    private static final String[] DEFAULT_COLUMNS = new String[]{
            OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE
    };

    public static Uri getUpdateApkUri() {
        return Uri.parse("content://" + AUTHORITY + "/" + UPDATE_FILE_NAME);
    }

    public static File getUpdateApkFile(android.content.Context context) {
        File dir = new File(context.getCacheDir(), "updates");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return new File(dir, UPDATE_FILE_NAME);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (getContext() == null) throw new FileNotFoundException("Context unavailable");
        File apkFile = getUpdateApkFile(getContext());
        if (!apkFile.exists()) {
            throw new FileNotFoundException("Update APK not found: " + apkFile.getAbsolutePath());
        }
        return ParcelFileDescriptor.open(apkFile, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        if (getContext() == null) return null;
        File apkFile = getUpdateApkFile(getContext());
        if (projection == null || projection.length == 0) {
            projection = DEFAULT_COLUMNS;
        }

        String[] cols = new String[projection.length];
        Object[] values = new Object[projection.length];
        int i = 0;
        for (String col : projection) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                cols[i] = OpenableColumns.DISPLAY_NAME;
                values[i++] = UPDATE_FILE_NAME;
            } else if (OpenableColumns.SIZE.equals(col)) {
                cols[i] = OpenableColumns.SIZE;
                values[i++] = apkFile.exists() ? apkFile.length() : 0L;
            }
        }
        String[] finalCols = new String[i];
        Object[] finalVals = new Object[i];
        System.arraycopy(cols, 0, finalCols, 0, i);
        System.arraycopy(values, 0, finalVals, 0, i);

        MatrixCursor cursor = new MatrixCursor(finalCols, 1);
        cursor.addRow(finalVals);
        return cursor;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
