package id.std.video;

import android.content.ContentResolver;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.net.Uri;
import java.io.IOException;

final class NativeThumbnail {
    private static final boolean LOADED = load();

    private NativeThumbnail() {}

    private static boolean load() {
        try { System.loadLibrary("iing_thumbnail"); return true; }
        catch (LinkageError | SecurityException unavailable) { return false; }
    }

    static Bitmap decode(ContentResolver resolver, Uri uri) throws IOException {
        if (!LOADED) return null;
        try (AssetFileDescriptor file = resolver.openAssetFileDescriptor(uri, "r")) {
            if (file == null) return null;
            int[] frame = read(file.getParcelFileDescriptor().getFd(), file.getStartOffset(), file.getLength());
            if (frame == null || frame.length < 3) return null;
            int w = frame[0], h = frame[1];
            if (w < 1 || w > 256 || h < 1 || h > 192 || w * h != frame.length - 2) return null;
            return Bitmap.createBitmap(frame, 2, w, w, h, Bitmap.Config.ARGB_8888);
        }
    }

    private static native int[] read(int fd, long offset, long length);
}
