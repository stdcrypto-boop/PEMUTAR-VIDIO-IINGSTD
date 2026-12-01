package id.std.video;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class ThumbnailPolicy {
    static final int BRIGHT = 10000;
    private ThumbnailPolicy() {}

    static String cacheKey(String uri, long modified, long bytes, long generation,
                           long duration, String name, String folder) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String identity = uri + "\0" + modified + "\0" + bytes + "\0" + generation +
                    "\0" + duration + "\0" + name + "\0" + folder;
            byte[] hash = digest.digest(identity.getBytes(StandardCharsets.UTF_8));
            char[] encoded = new char[hash.length * 2];
            final String hex = "0123456789abcdef";
            for (int i = 0; i < hash.length; i++) {
                encoded[i * 2] = hex.charAt((hash[i] & 255) >>> 4);
                encoded[i * 2 + 1] = hex.charAt(hash[i] & 15);
            }
            return new String(encoded);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static int score(int[] colors) {
        int lit = 0, sum = 0;
        for (int color : colors) {
            int light = (77 * ((color >>> 16) & 255) +
                    150 * ((color >>> 8) & 255) + 29 * (color & 255)) >>> 8;
            sum += light;
            if (light >= 24) lit++;
        }
        return (lit >= 12 && sum >= 64 * 18 ? BRIGHT : 0) + sum;
    }

    static long[] positions(long durationMs) {
        if (durationMs <= 0 || durationMs > 7L * 24 * 3600 * 1000) return new long[]{-1, 0};
        long us = durationMs * 1000;
        return new long[]{us * 18 / 100, us / 2, us * 8 / 10};
    }
}
