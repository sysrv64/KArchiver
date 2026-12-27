package com.kerneldroid.karchiver.externaldocs;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class ExternalDocumentTestProvider extends ContentProvider {

    public static final String MODE_FILE = "file";
    public static final String MODE_PIPE = "pipe";
    public static final String ARCHIVE_PIPE = "archive-pipe";
    public static final String MODE_COPY = "copy";
    public static final String MODE_OWN = "own";
    /** A copy in shared storage beside the original, as a provider exposing snapshots might return. */
    public static final String MODE_SHARED_SNAPSHOT = "shared-snapshot";

    /** Shared-storage fixtures live in directories with this prefix under Documents. */
    public static final String FIXTURE_DIR_PREFIX = "karchiver-external-";

    public static Uri buildUri(String authority, String mode, File file, String displayName) {
        Uri.Builder builder = new Uri.Builder()
                .scheme("content")
                .authority(authority)
                .appendPath(mode)
                .appendQueryParameter("path", file.getAbsolutePath());
        if (displayName != null) {
            builder.appendQueryParameter("name", displayName);
        }
        return builder.build();
    }

    public static Uri buildOwnUri(String authority, String name, String text) {
        return new Uri.Builder()
                .scheme("content")
                .authority(authority)
                .appendPath(MODE_OWN)
                .appendQueryParameter("path", name)
                .appendQueryParameter("text", text)
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    /**
     * The fixture file named by [uri]: only inside the tests' own Documents fixture directories or
     * the app under test's Android/media directory, never an arbitrary path.
     */
    private File target(Uri uri) throws FileNotFoundException {
        String path = uri.getQueryParameter("path");
        if (path == null) {
            throw new FileNotFoundException("missing path");
        }
        File file;
        try {
            file = new File(path).getCanonicalFile();
        } catch (IOException e) {
            throw new FileNotFoundException("bad path");
        }
        File storage = Environment.getExternalStorageDirectory();
        String own = getContext().getPackageName();
        String appUnderTest = own.endsWith(".test") ? own.substring(0, own.length() - ".test".length()) : own;
        File documents = new File(storage, Environment.DIRECTORY_DOCUMENTS);
        File appMedia = new File(storage, "Android/media/" + appUnderTest);
        File fixtureDir = file.getParentFile();
        while (fixtureDir != null && fixtureDir.getParentFile() != null && !documents.equals(fixtureDir.getParentFile())) {
            fixtureDir = fixtureDir.getParentFile();
        }
        boolean inFixtureDir = fixtureDir != null && documents.equals(fixtureDir.getParentFile()) &&
                fixtureDir.getName().startsWith(FIXTURE_DIR_PREFIX);
        boolean inAppMedia = file.getPath().startsWith(appMedia.getPath() + "/");
        if (!inFixtureDir && !inAppMedia) {
            throw new FileNotFoundException("not a fixture path");
        }
        return file;
    }

    private static boolean isArchivePipe(Uri uri) {
        return uri.getPathSegments().size() == 1 && ARCHIVE_PIPE.equals(uri.getPathSegments().get(0));
    }

    private static byte[] archiveFixture() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            ZipEntry entry = new ZipEntry("from-provider.txt");
            entry.setTime(0L);
            zip.putNextEntry(entry);
            zip.write("incoming test archive".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        if (isArchivePipe(uri)) {
            MatrixCursor zip = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
            try {
                zip.addRow(new Object[] {"provider-archive.zip", archiveFixture().length});
            } catch (IOException ignored) {
                return null;
            }
            return zip;
        }
        File file;
        if (MODE_OWN.equals(uri.getPathSegments().isEmpty() ? null : uri.getPathSegments().get(0))) {
            MatrixCursor own = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
            own.addRow(new Object[] {uri.getQueryParameter("path"), 0});
            return own;
        }
        try {
            file = target(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        String name = uri.getQueryParameter("name");
        MatrixCursor cursor = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        cursor.addRow(new Object[] {name != null ? name : file.getName(), file.length()});
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return isArchivePipe(uri) ? "application/zip" : "text/plain";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (isArchivePipe(uri)) {
            if (!"r".equals(mode)) throw new FileNotFoundException("read only");
            try {
                return pipeBytes(archiveFixture());
            } catch (IOException e) {
                throw new FileNotFoundException(e.getMessage());
            }
        }
        String kind = uri.getPathSegments().isEmpty() ? MODE_FILE : uri.getPathSegments().get(0);
        if (MODE_OWN.equals(kind)) {
            String name = uri.getQueryParameter("path");
            if (name == null || name.contains("/")) {
                throw new FileNotFoundException("bad name");
            }
            File own = new File(getContext().getFilesDir(), name);
            try (OutputStream out = new FileOutputStream(own)) {
                out.write(uri.getQueryParameter("text").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new FileNotFoundException(e.getMessage());
            }
            return ParcelFileDescriptor.open(own, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        File file = target(uri);
        if (MODE_PIPE.equals(kind)) {
            return openPipe(file);
        }
        if (MODE_SHARED_SNAPSHOT.equals(kind)) {
            File snapshot = new File(file.getParentFile(), "snapshot-" + file.getName());
            if (!snapshot.exists()) {
                copyFile(file, snapshot);
            }
            return ParcelFileDescriptor.open(snapshot, ParcelFileDescriptor.parseMode(mode));
        }
        if (MODE_COPY.equals(kind)) {
            File copy = new File(getContext().getCacheDir(), "snapshot-" + System.nanoTime() + ".txt");
            copyFile(file, copy);
            return ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode));
    }

    private static ParcelFileDescriptor openPipe(File file) throws FileNotFoundException {
        final byte[] bytes;
        try (InputStream in = new FileInputStream(file)) {
            bytes = readAll(in);
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        return pipeBytes(bytes);
    }

    private static ParcelFileDescriptor pipeBytes(byte[] bytes) throws FileNotFoundException {
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final ParcelFileDescriptor writeSide = pipe[1];
            new Thread(() -> {
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(writeSide)) {
                    out.write(bytes);
                } catch (IOException ignored) {
                }
            }).start();
            return pipe[0];
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    private static void copyFile(File from, File to) throws FileNotFoundException {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            out.write(readAll(in));
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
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
