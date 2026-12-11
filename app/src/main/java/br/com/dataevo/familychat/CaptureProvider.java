package br.com.dataevo.familychat;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.*;
import java.util.*;
import java.util.regex.Pattern;

public final class CaptureProvider extends ContentProvider {
    private static final Pattern NAME_PATTERN = Pattern.compile("^cam-[a-f0-9-]{8,64}\\.jpg$");

    static File captureDir(Context c) {
        File dir = new File(c.getCacheDir(), "capture");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    static File createTempPhoto(Context c) throws IOException {
        File dir = captureDir(c);
        String name = "cam-" + UUID.randomUUID().toString().toLowerCase(Locale.ROOT) + ".jpg";
        File f = new File(dir, name);
        if (!f.exists() && !f.createNewFile()) throw new IOException("Não foi possível criar arquivo temporário");
        return f;
    }

    static Uri uriFor(Context c, File f) {
        return new Uri.Builder()
            .scheme("content")
            .authority(c.getPackageName() + ".capture")
            .appendPath(f.getName())
            .build();
    }

    static void clearCache(Context c) {
        File dir = new File(c.getCacheDir(), "capture");
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) f.delete();
        }
    }

    private File resolveSafe(Uri uri) throws FileNotFoundException {
        Context c = getContext();
        if (c == null || uri == null) throw new FileNotFoundException("URI inválida");
        List<String> segments = uri.getPathSegments();
        if (segments == null || segments.size() != 1) throw new FileNotFoundException("Caminho inválido");
        String name = segments.get(0);
        if (name == null || !NAME_PATTERN.matcher(name).matches()) throw new FileNotFoundException("Nome inválido");
        try {
            File base = captureDir(c).getCanonicalFile();
            File target = new File(base, name).getCanonicalFile();
            String basePath = base.getPath();
            String prefix = basePath.endsWith(File.separator) ? basePath : basePath + File.separator;
            if (!target.getPath().startsWith(prefix)) throw new FileNotFoundException("Fora do diretório permitido");
            return target;
        } catch (IOException e) {
            throw new FileNotFoundException("Arquivo indisponível");
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolveSafe(uri);
        int flags;
        if ("r".equals(mode)) {
            flags = ParcelFileDescriptor.MODE_READ_ONLY;
        } else if ("w".equals(mode) || "wt".equals(mode)) {
            flags = ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE;
        } else if ("rw".equals(mode) || "rwt".equals(mode)) {
            flags = ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE;
            if ("rwt".equals(mode)) flags |= ParcelFileDescriptor.MODE_TRUNCATE;
        } else {
            throw new IllegalArgumentException("Modo não suportado: " + mode);
        }
        return ParcelFileDescriptor.open(f, flags);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File f;
        try {
            f = resolveSafe(uri);
        } catch (FileNotFoundException e) {
            return new MatrixCursor(new String[0]);
        }
        String[] cols = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        String[] outCols = new String[cols.length];
        Object[] values = new Object[cols.length];
        int i = 0;
        for (String col : cols) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                outCols[i] = OpenableColumns.DISPLAY_NAME;
                values[i++] = f.getName();
            } else if (OpenableColumns.SIZE.equals(col)) {
                outCols[i] = OpenableColumns.SIZE;
                values[i++] = f.length();
            }
        }
        MatrixCursor cursor = new MatrixCursor(Arrays.copyOf(outCols, i), 1);
        cursor.addRow(Arrays.copyOf(values, i));
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        try {
            resolveSafe(uri);
            return "image/jpeg";
        } catch (FileNotFoundException e) {
            return null;
        }
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        try {
            File f = resolveSafe(uri);
            return f.delete() ? 1 : 0;
        } catch (FileNotFoundException e) {
            return 0;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Não suportado");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Não suportado");
    }
}
