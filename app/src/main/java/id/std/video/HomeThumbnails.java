package id.std.video;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.SystemClock;
import android.util.LruCache;
import android.util.Size;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Serial thumbnail processing driven by the current grid viewport. */
final class HomeThumbnails implements AutoCloseable {
    static final class Request {
        final Uri uri;
        final String key;
        final long durationMs;
        Request(Uri uri, String key, long durationMs) {
            this.uri = uri; this.key = key; this.durationMs = durationMs;
        }
    }
    interface Listener { void ready(String key, Bitmap bitmap); }

    private static final int MAX_WIDTH = 256, MAX_HEIGHT = 192;
    private static final int MAX_VISIBLE = 96;
    private static final long RETRY_MS = 120_000L;
    private static final long DISK_LIMIT = 32L * 1024 * 1024;
    private final Context context;
    private final File directory;
    private final Handler main;
    private final Listener listener;
    private final LruCache<String, Bitmap> ram = new LruCache<>(6 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
    };
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> new Thread(() -> {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        task.run();
    }, "video-home-covers"));
    private final LinkedHashMap<String, Request> pending = new LinkedHashMap<>();
    private final LruCache<String, Long> retryAfter = new LruCache<>(256);
    private Set<String> wanted = new HashSet<>();
    private Set<String> latestLibrary;
    private Set<String> purgeFor;
    private CancellationSignal platformRequest;
    private String activeKey;
    private boolean running, closed, paused = true;
    private int writes;

    HomeThumbnails(Context context, Handler main, Listener listener) {
        this.context = context.getApplicationContext();
        this.main = main;
        this.listener = listener;
        directory = new File(context.getCacheDir(), "video-thumbnails-v2");
    }

    Bitmap cached(String key) { return ram.get(key); }

    synchronized void setPaused(boolean paused) {
        this.paused = paused;
        if (paused) {
            pending.clear();
            wanted.clear();
            if (platformRequest != null) platformRequest.cancel();
        }
    }

    synchronized void visible(List<Request> requests) {
        if (closed || paused) return;
        pending.clear();
        wanted = new HashSet<>();
        for (Request request : requests) {
            if (wanted.size() >= MAX_VISIBLE) break;
            wanted.add(request.key);
            Long timeout = retryAfter.get(request.key);
            if (cached(request.key) == null && !request.key.equals(activeKey) &&
                (timeout == null || timeout <= SystemClock.elapsedRealtime())) pending.put(request.key, request);
        }
        startWorker();
    }

    /** Called only after MediaStore returns a complete, successful snapshot. */
    synchronized void reconcile(Set<String> keys) {
        if (closed) return;
        latestLibrary = keys;
        purgeFor = keys;
        for (String key : new ArrayList<>(ram.snapshot().keySet())) {
            if (!keys.contains(key)) ram.remove(key);
        }
        startWorker();
    }

    synchronized void trim() {
        ram.evictAll();
        pending.clear();
        wanted.clear();
        if (platformRequest != null) platformRequest.cancel();
    }

    private void startWorker() {
        if (!running && (!pending.isEmpty() || purgeFor != null)) {
            running = true;
            worker.execute(this::drain);
        }
    }

    private synchronized boolean isWanted(String key) {
        return !closed && !paused && wanted.contains(key) &&
                (latestLibrary == null || latestLibrary.contains(key));
    }

    private void drain() {
        try {
            while (true) {
                Set<String> cleanup;
                Request request;
                synchronized (this) {
                    if (closed) return;
                    cleanup = purgeFor;
                    purgeFor = null;
                    request = !paused && !pending.isEmpty() ? pending.values().iterator().next() : null;
                    activeKey = request == null ? null : request.key;
                    if (request != null) pending.remove(request.key);
                    if (request == null && cleanup == null) return;
                }
                if (cleanup != null) prune(cleanup);
                if (request == null || !isWanted(request.key)) continue;
                try {
                    Bitmap image = get(request);
                    if (image == null) {
                        if (isWanted(request.key)) retryAfter.put(request.key, SystemClock.elapsedRealtime() + RETRY_MS);
                    } else if (isWanted(request.key)) {
                        ram.put(request.key, image);
                        retryAfter.remove(request.key);
                        main.post(() -> { if (isWanted(request.key)) listener.ready(request.key, image); });
                    } else image.recycle();
                } catch (RuntimeException | java.io.IOException error) {
                    if (isWanted(request.key)) retryAfter.put(request.key, SystemClock.elapsedRealtime() + RETRY_MS);
                }
            }
        } finally {
            synchronized (this) {
                activeKey = null;
                running = false;
                if (!closed) startWorker();
            }
        }
    }

    private Bitmap get(Request request) throws java.io.IOException {
        File cache = new File(directory, request.key + ".jpg");
        if (cache.isFile()) {
            Bitmap image = BitmapFactory.decodeFile(cache.getAbsolutePath());
            if (image != null) {
                long now = System.currentTimeMillis();
                if (now - cache.lastModified() > 86_400_000L) cache.setLastModified(now);
                return image;
            }
            cache.delete();
        }
        Bitmap image = extract(request);
        if (image != null && isWanted(request.key)) {
            try { store(cache, image); }
            catch (java.io.IOException ignored) { /* Keep a valid RAM cover if disk cache is full. */ }
        }
        return image;
    }

    private Bitmap extract(Request request) {
        Candidate candidate = new Candidate();
        if (Build.VERSION.SDK_INT >= 29 && isWanted(request.key)) {
            CancellationSignal cancel = new CancellationSignal();
            synchronized (this) {
                if (!isWanted(request.key)) return null;
                platformRequest = cancel;
            }
            try {
                candidate.offer(context.getContentResolver().loadThumbnail(request.uri,
                        new Size(MAX_WIDTH, MAX_HEIGHT), cancel));
            } catch (java.io.IOException | RuntimeException ignored) {
            } finally {
                synchronized (this) { platformRequest = null; }
            }
        }
        if (candidate.bright() || !isWanted(request.key)) return candidate.bitmap;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, request.uri);
            long length = request.durationMs;
            if (length <= 0) {
                String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (duration != null) length = Long.parseLong(duration);
            }
            for (long position : ThumbnailPolicy.positions(length)) {
                if (!isWanted(request.key) || candidate.bright()) break;
                if (Build.VERSION.SDK_INT >= 27) {
                    try { candidate.offer(retriever.getScaledFrameAtTime(position,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MAX_WIDTH, MAX_HEIGHT)); }
                    catch (RuntimeException unavailable) { break; }
                } else {
                    int w = Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                    int h = Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                    if (w > 0 && h > 0 && (long)w * h <= 2_100_000L) {
                        candidate.offer(retriever.getFrameAtTime(position, MediaMetadataRetriever.OPTION_CLOSEST_SYNC));
                    }
                    break;
                }
            }
        } catch (RuntimeException ignored) {
        } finally {
            try { retriever.release(); } catch (Exception ignored) {}
        }
        if (!candidate.bright() && isWanted(request.key)) {
            try { candidate.offer(NativeThumbnail.decode(context.getContentResolver(), request.uri)); }
            catch (java.io.IOException | RuntimeException ignored) {}
        }
        return candidate.bitmap;
    }

    private static final class Candidate {
        Bitmap bitmap;
        int score = -1;
        boolean bright() { return score >= ThumbnailPolicy.BRIGHT; }

        void offer(Bitmap frame) {
            if (frame == null) return;
            Bitmap source = frame;
            if (frame.getConfig() == Bitmap.Config.HARDWARE) {
                frame = frame.copy(Bitmap.Config.ARGB_8888, false);
                source.recycle();
                if (frame == null) return;
            }
            int width = frame.getWidth(), height = frame.getHeight();
            float ratio = Math.min(1f, Math.min(MAX_WIDTH / (float)width, MAX_HEIGHT / (float)height));
            if (ratio < 1f) {
                Bitmap smaller = Bitmap.createScaledBitmap(frame, Math.max(1, Math.round(width * ratio)),
                        Math.max(1, Math.round(height * ratio)), true);
                if (smaller != frame) frame.recycle();
                frame = smaller;
            }
            int[] pixels = new int[64];
            for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) {
                pixels[y * 8 + x] = frame.getPixel((2*x+1) * frame.getWidth()/16, (2*y+1) * frame.getHeight()/16);
            }
            int points = ThumbnailPolicy.score(pixels);
            if (points > score) {
                if (bitmap != null) bitmap.recycle();
                bitmap = frame;
                score = points;
            } else frame.recycle();
        }
    }

    private void store(File dest, Bitmap bitmap) throws java.io.IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) return;
        File part = File.createTempFile("thumb-", ".part", directory);
        try {
            try (FileOutputStream output = new FileOutputStream(part)) {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 80, output)) return;
            }
            // Reconcile and publication run on the same worker.
            if (!part.renameTo(dest)) return;
            if (++writes % 24 == 0) prune(null);
        } finally { part.delete(); }
    }

    private void prune(Set<String> valid) {
        File[] legacy = new File(context.getFilesDir(), "video-covers-v1").listFiles();
        if (legacy != null) for (File file : legacy) {
            if (file.isFile() && file.getName().matches("[0-9a-f]{64}\\.(jpg|miss|part)")) file.delete();
        }
        File[] files = directory.listFiles();
        if (files == null) return;
        Arrays.sort(files, java.util.Comparator.comparingLong(File::lastModified));
        long total = 0;
        int count = 0;
        for (File file : files) {
            String name = file.getName();
            if (!file.isFile()) continue;
            if (name.endsWith(".part") || (valid != null && name.endsWith(".jpg") &&
                    !valid.contains(name.substring(0, name.length() - 4)))) {
                file.delete();
            } else { total += file.length(); count++; }
        }
        for (File file : files) {
            if (total <= DISK_LIMIT && count <= 1600) break;
            if (!file.isFile()) continue;
            long bytes = file.length();
            if (file.delete()) { total -= bytes; count--; }
        }
    }

    @Override public synchronized void close() {
        closed = true;
        setPaused(true);
        purgeFor = null;
        worker.shutdownNow();
        ram.evictAll();
    }
}
