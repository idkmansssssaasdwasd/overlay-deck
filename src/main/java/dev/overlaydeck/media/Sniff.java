package dev.overlaydeck.media;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Detects media type from magic bytes (extension only as fallback). */
public final class Sniff {
    public enum Kind { IMAGE, VIDEO, UNSUPPORTED }

    private Sniff() {}

    public static Kind kind(Path p) throws IOException {
        byte[] b = new byte[16];
        int n;
        try (InputStream in = Files.newInputStream(p)) {
            n = in.readNBytes(b, 0, 16);
        }
        if (n >= 4 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return Kind.IMAGE;
        if (n >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return Kind.IMAGE;
        if (n >= 3 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return Kind.IMAGE;
        if (n >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return Kind.IMAGE;
        if (n >= 8 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') return Kind.VIDEO; // MP4 / MOV / M4V
        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".mp4") || name.endsWith(".m4v") || name.endsWith(".mov")) return Kind.VIDEO;
        if (name.endsWith(".bmp")) return Kind.IMAGE;
        return Kind.UNSUPPORTED;
    }

    public static String extension(Path p) throws IOException {
        byte[] b = new byte[16];
        int n;
        try (InputStream in = Files.newInputStream(p)) {
            n = in.readNBytes(b, 0, 16);
        }
        if (n >= 4 && (b[0] & 0xFF) == 0x89 && b[1] == 'P') return ".png";
        if (n >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return ".jpg";
        if (n >= 3 && b[0] == 'G' && b[1] == 'I') return ".gif";
        if (n >= 12 && b[0] == 'R' && b[8] == 'W') return ".webp";
        if (n >= 8 && b[4] == 'f' && b[5] == 't') return ".mp4";
        return ".bin";
    }
}
