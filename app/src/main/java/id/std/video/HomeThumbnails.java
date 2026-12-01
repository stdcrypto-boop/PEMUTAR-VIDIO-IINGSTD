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
        final boolean avi;
        Request(Uri uri, String key, long durationMs, String name) {
            this.uri = uri; this.key = key; this.durationMs = durationMs;
            avi = name != null && name.toLowerCase(java.util.Locale.ROOT).endsWith(".avi");
        }
    }
    interface Listener { void ready(String key, Bitmap bitmap); }

    private static final int MAX_WIDTH = 256, MAX_HEIGHT = 192;
    private static final int MAX_VISIBLE = 96;
    private static final long RETRY_MS = 120_000L;
    private static final long DISK_LIMIT = 96L * 1024 * 1024;
    private static final int DISK_ENTRIES = 6000;
    private static final long DISK_RETRY_MS = 24L * 60 * 60 * 1000;
    private static final long PREFETCH_PAUSE_MS = 240;
    private static final long PREFETCH_IDLE_MS = 450;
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
    private List<Request> library = java.util.Collections.emptyList();
    private int nextBackground;
    private long lastViewportUpdate;
    private boolean activeBackground, diskReady;
    private final Runnable backgroundTick = this::wakeBackground;
    private CancellationSignal platformRequest;
    private String activeKey;
    private boolean running, closed, paused = true;
    private int writes;

    HomeThumbnails(Context context, Handler main, Listener listener) {
        this.context = context.getApplicationContext();
        this.main = main;
        this.listener = listener;
        directory = new File(context.getFilesDir(), "video-thumbnails");
    }

    Bitmap cached(String key) { return ram.get(key); }

    synchronized void setPaused(boolean paused) {
        this.paused = paused;
        if (paused) {
            main.removeCallbacks(backgroundTick);
            pending.clear();
            wanted.clear();
            if (platformRequest != null) platformRequest.cancel();
        }
    }

    synchronized void visible(List<Request> requests) {
        if (closed || paused) return;
        pending.clear();
        wanted = new HashSet<>();
        lastViewportUpdate = SystemClock.elapsedRealtime();
        for (Request request : requests) {
            if (wanted.size() >= MAX_VISIBLE) break;
            wanted.add(request.key);
            Long timeout = retryAfter.get(request.key);
            if (cached(request.key) == null && (!request.key.equals(activeKey) || activeBackground) &&
                (timeout == null || timeout <= SystemClock.elapsedRealtime())) pending.put(request.key, request);
        }
        startWorker();
        scheduleBackground(PREFETCH_IDLE_MS);
    }

    /** Called only after MediaStore returns a complete, successful snapshot. */
    synchronized void reconcile(Set<String> keys, List<Request> clips) {
        if (closed || keys.equals(latestLibrary)) return;
        latestLibrary = keys;
        library = clips;
        nextBackground = 0;
        purgeFor = keys;
        for (String key : new ArrayList<>(ram.snapshot().keySet())) {
            if (!keys.contains(key)) ram.remove(key);
        }
        startWorker();
        scheduleBackground(PREFETCH_IDLE_MS);
    }

    synchronized void trim() {
        ram.evictAll();
        pending.clear();
        wanted.clear();
        main.removeCallbacks(backgroundTick);
        if (platformRequest != null) platformRequest.cancel();
    }

    private void scheduleBackground(long delay) {
        main.removeCallbacks(backgroundTick);
        if (!closed && !paused && nextBackground < library.size()) main.postDelayed(backgroundTick, delay);
    }

    private synchronized void wakeBackground() {
        startWorker();
        if (!running && !closed && !paused) scheduleBackground(10_000);
    }

    private boolean backgroundAllowed() {
        if (closed || paused || nextBackground >= library.size() || !pending.isEmpty() ||
           SystemClock.elapsedRealtime() - lastViewportUpdate < PREFETCH_IDLE_MS) return false;
        android.os.PowerManager power = context.getSystemService(android.os.PowerManager.class);
        return power == null || (!power.isPowerSaveMode() && (Build.VERSION.SDK_INT < 29 ||
                power.getCurrentThermalStatus() < android.os.PowerManager.THERMAL_STATUS_MODERATE));
    }

    private void startWorker() {
        if (!running && (!pending.isEmpty() || purgeFor != null || backgroundAllowed())) {
            running = true;
            worker.execute(this::drain);
        }
    }

    private synchronized boolean isWanted(String key) {
        return !closed && !paused && (wanted.contains(key) ||
                activeBackground && key.equals(activeKey) && pending.isEmpty() &&
                SystemClock.elapsedRealtime() - lastViewportUpdate >= PREFETCH_IDLE_MS) &&
                current(key);
    }

    private synchronized boolean current(String key) {
        return !closed && (latestLibrary == null || latestLibrary.contains(key));
    }

    private void drain() {
        try {
            prepareDisk();
            while (true) {
                Set<String> cleanup;
                Request request;
                boolean background;
                synchronized (this) {
                    if (closed) return;
                    cleanup = purgeFor;
                    purgeFor = null;
                    request = !paused && !pending.isEmpty() ? pending.values().iterator().next() : null;
                    background = request == null && backgroundAllowed();
                    if (background) request = library.get(nextBackground++);
                    activeBackground = background;
                    activeKey = request == null ? null : request.key;
                    if (request != null) pending.remove(request.key);
                    if (request == null && cleanup == null) return;
                }
                if (cleanup != null) prune(cleanup);
                if (request == null) continue;
                if (!isWanted(request.key)) continue;
                String key = request.key;
                try {
                    Bitmap image = get(request, background);
                    if (image == null) {
                        if (!background && isWanted(request.key)) retryAfter.put(request.key, SystemClock.elapsedRealtime() + RETRY_MS);
                    } else if (isWanted(request.key)) {
                        ram.put(request.key, image);
                        retryAfter.remove(request.key);
                        main.post(() -> { if (isWanted(key)) listener.ready(key, image); });
                    } else image.recycle();
                } catch (RuntimeException | java.io.IOException error) {
                    if (!background && isWanted(request.key)) retryAfter.put(request.key, SystemClock.elapsedRealtime() + RETRY_MS);
                }
                if (background) return;
            }
        } finally {
            synchronized (this) {
                activeKey = null;
                running = false;
                if (!closed) {
                    if (!pending.isEmpty() || purgeFor != null) startWorker();
                    else if (backgroundAllowed()) scheduleBackground(PREFETCH_PAUSE_MS);
                }
            }
        }
    }

    private Bitmap get(Request request, boolean background) throws java.io.IOException {
        File cache = new File(directory, request.key + ".jpg");
        if (cache.isFile()) {
            if (background) return null; // An existing durable cover stays untouched.
            Bitmap image = BitmapFactory.decodeFile(cache.getAbsolutePath());
            if (image != null) {
                long now = System.currentTimeMillis();
                if (now - cache.lastModified() > 86_400_000L) cache.setLastModified(now);
                return image;
            }
            cache.delete();
        }
        File miss = new File(directory, request.key + ".miss");
        long now = System.currentTimeMillis();
        if (miss.isFile()) {
            long age = now - miss.lastModified();
            if (age >= 0 && age < DISK_RETRY_MS) return null;
            miss.delete();
        }
        Bitmap image = extract(request);
        if (image != null && current(request.key)) {
            try { store(cache, image);miss.delete(); }
            catch (java.io.IOException ignored) { /* Keep a valid RAM cover if disk cache is full. */ }
        } else if (image == null && isWanted(request.key)) {
            if (miss.createNewFile() && ++writes % 24 == 0) prune(null);
        }
        return image;
    }

    private Bitmap extract(Request request) {
        Candidate candidate = new Candidate();
        // Recovered AVI files often have no platform duration or thumbnail index.
        // Avoid paying for two Android probes before the AVI-capable decoder.
        if (request.avi && isWanted(request.key)) {
            offerNative(candidate, request);
            if (candidate.bright()) return candidate.bitmap;
        }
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
        if (!request.avi && !candidate.bright() && isWanted(request.key)) offerNative(candidate, request);
        return candidate.bitmap;
    }

    private void offerNative(Candidate candidate, Request request) {
        try { candidate.offer(NativeThumbnail.decode(context.getContentResolver(), request.uri)); }
        catch (java.io.IOException | RuntimeException ignored) {}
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

    private void prepareDisk() {
        if (diskReady) return;
        diskReady = true;
        if (!directory.isDirectory() && !directory.mkdirs()) return;
        File[] previous = new File(context.getCacheDir(), "video-thumbnails-v2").listFiles();
        if (previous != null) for (File file : previous) {
            if (file.isFile() && file.getName().matches("[0-9a-f]{64}\\.jpg")) {
                File dest = new File(directory, file.getName());
                if (!dest.exists()) file.renameTo(dest);
            }
        }
        File[] legacy = new File(context.getFilesDir(), "video-covers-v1").listFiles();
        if (legacy != null) for (File file : legacy) {
            if (file.isFile() && file.getName().matches("[0-9a-f]{64}\\.(jpg|miss|part)")) file.delete();
        }
    }

    private void prune(Set<String> valid) {
        File[] files = directory.listFiles();
        if (files == null) return;
        Arrays.sort(files, java.util.Comparator.comparingLong(File::lastModified));
        long total = 0;
        int count = 0;
        for (File file : files) {
            String name = file.getName();
            if (!file.isFile()) continue;
            if (name.endsWith(".part") || (valid != null && (name.endsWith(".jpg") || name.endsWith(".miss")) &&
                    !valid.contains(name.substring(0, name.lastIndexOf('.'))))) {
                file.delete();
            } else { total += file.length(); count++; }
        }
        for (File file : files) {
            if (total <= DISK_LIMIT && count <= DISK_ENTRIES) break;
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
