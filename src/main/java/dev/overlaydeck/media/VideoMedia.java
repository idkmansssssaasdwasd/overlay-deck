package dev.overlaydeck.media;

import net.minecraft.resources.Identifier;
import java.nio.file.Path;
import org.jcodec.api.FrameGrab;
import org.jcodec.api.PictureWithMetadata;
import org.jcodec.common.io.NIOUtils;
import org.jcodec.common.io.SeekableByteChannel;
import org.jcodec.common.model.ColorSpace;
import org.jcodec.common.model.Picture;

/**
 * H.264 MP4 playback, video only (no audio), decoded with JCodec on a background thread.
 * The decoder thread converts YUV to ARGB into a spare buffer and hands it over; the render thread
 * only does the texture upload. Frames that are too late are dropped instead of stalling anything.
 */
public final class VideoMedia extends Media {
    private static final int MAX_DIM = 1280; // decode output is subsampled to at most this wide/tall

    private final Path path;
    private final Thread thread;
    private final Object lock = new Object();

    private volatile boolean closed, eof;
    private volatile String error;
    private volatile boolean paused, suspended, loop;
    private volatile double speed;
    private volatile double seekReq = -1;
    private volatile double position, duration;
    private volatile int outW, outH;

    private int[] front, spare; // guarded by lock
    private boolean fresh;      // guarded by lock

    private GpuImage gpu; // render thread only

    public VideoMedia(Path path, boolean loop, double speed, boolean startPaused) {
        this.path = path;
        this.loop = loop;
        this.speed = speed;
        this.paused = startPaused;
        this.thread = new Thread(this::run, "OverlayDeck-Video");
        this.thread.setDaemon(true);
        this.thread.start();
    }

    // ---------- controls (render thread) ----------
    @Override public boolean isVideo() { return true; }
    public boolean playing() { return !paused && !eof; }
    public void play() { if (eof) seek(0); paused = false; }
    public void pause() { paused = true; }
    public void togglePlay() { if (playing()) pause(); else play(); }
    public void seek(double sec) { seekReq = Math.max(0, sec); }
    public void setLoop(boolean l) { loop = l; }
    public void setSpeed(double s) { speed = s; }
    public double position() { return position; }
    public double duration() { return duration; }
    public String error() { return error; }
    @Override public void setSuspended(boolean s) { suspended = s; }

    @Override public int width() { return outW; }
    @Override public int height() { return outH; }
    @Override public Identifier texture() { return gpu == null ? null : gpu.id; }

    @Override
    public void tick() {
        int[] f;
        int fw, fh;
        synchronized (lock) {
            if (!fresh) return;
            f = front;
            front = null;
            fresh = false;
            fw = outW;
            fh = outH;
        }
        if (f == null) return;
        if (gpu == null || gpu.width != fw || gpu.height != fh) {
            if (gpu != null) gpu.close();
            gpu = new GpuImage(fw, fh);
        }
        gpu.upload(f);
        synchronized (lock) {
            if (spare == null) spare = f; // recycle buffer
        }
    }

    @Override
    public void close() {
        closed = true;
        thread.interrupt();
        if (gpu != null) gpu.close();
        gpu = null;
    }

    // ---------- decoder thread ----------
    private void run() {
        SeekableByteChannel ch = null;
        try {
            ch = NIOUtils.readableChannel(path.toFile());
            FrameGrab grab = FrameGrab.createFrameGrab(ch);
            duration = grab.getVideoTrack().getMeta().getTotalDuration();

            double clock = 0;
            long last = System.nanoTime();
            boolean showNext = true; // always decode+show one frame, even when paused (first frame / after seek)
            PictureWithMetadata pending = null;

            while (!closed) {
                double s = seekReq;
                if (s >= 0) {
                    seekReq = -1;
                    grab.seekToSecondPrecise(Math.min(s, Math.max(0, duration - 0.05)));
                    clock = s;
                    pending = null;
                    showNext = true;
                    eof = false;
                    last = System.nanoTime();
                }
                long now = System.nanoTime();
                boolean playing = !paused && !suspended && !eof;
                if (playing) clock += (now - last) / 1e9 * speed;
                last = now;
                if (!playing && !showNext) {
                    Thread.sleep(15);
                    continue;
                }

                if (pending == null) {
                    pending = grab.getNativeFrameWithMetadata();
                    if (pending == null) { // end of stream
                        if (loop) {
                            grab.seekToSecondPrecise(0);
                            clock = 0;
                            last = System.nanoTime();
                            showNext = true;
                        } else {
                            eof = true;
                            paused = true;
                            position = duration;
                        }
                        continue;
                    }
                }

                double pts = pending.getTimestamp();
                if (!showNext && pts > clock) { // not due yet
                    Thread.sleep((long) Math.min(10, Math.max(1, (pts - clock) * 1000 / Math.max(0.1, speed))));
                    continue;
                }
                boolean tooLate = !showNext && (clock - pts) > 0.2; // drop instead of falling further behind
                if (!tooLate) publish(pending.getPicture());
                position = pts;
                pending = null;
                showNext = false;
            }
        } catch (InterruptedException ignored) {
            // closing
        } catch (Throwable t) {
            if (!closed) {
                String m = t.getMessage();
                error = "Cannot decode this video (this build plays H.264 MP4 only): "
                        + t.getClass().getSimpleName() + (m == null ? "" : " - " + m);
            }
        } finally {
            NIOUtils.closeQuietly(ch);
        }
    }

    /** YUV420 (full range, BT.601) -> ARGB, subsampled so the longest side is <= MAX_DIM. */
    private void publish(Picture pic) {
        if (pic.getColor() != ColorSpace.YUV420J) throw new UnsupportedOperationException("unexpected colour space " + pic.getColor());
        int cw = pic.getCroppedWidth(), chh = pic.getCroppedHeight();
        int step = Math.max(1, (int) Math.ceil(Math.max(cw, chh) / (double) MAX_DIM));
        int ow = cw / step, oh = chh / step;
        int n = ow * oh;

        int[] buf;
        synchronized (lock) {
            buf = spare;
            spare = null;
        }
        if (buf == null || buf.length != n) buf = new int[n];

        byte[] yp = pic.getPlaneData(0), up = pic.getPlaneData(1), vp = pic.getPlaneData(2);
        int ls = pic.getPlaneWidth(0), cs = pic.getPlaneWidth(1);
        int i = 0;
        for (int oy = 0; oy < oh; oy++) {
            int sy = oy * step;
            for (int ox = 0; ox < ow; ox++) {
                int sx = ox * step;
                int y = yp[sy * ls + sx] + 128;       // JCodec stores samples minus 128 in signed bytes
                int d = up[(sy >> 1) * cs + (sx >> 1)]; // chroma already centred on 0
                int e = vp[(sy >> 1) * cs + (sx >> 1)];
                int r = y + ((359 * e) >> 8);
                int g = y - ((88 * d + 183 * e) >> 8);
                int b = y + ((454 * d) >> 8);
                r = r < 0 ? 0 : Math.min(r, 255);
                g = g < 0 ? 0 : Math.min(g, 255);
                b = b < 0 ? 0 : Math.min(b, 255);
                buf[i++] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        synchronized (lock) {
            if (front != null) spare = front;
            front = buf;
            fresh = true;
            outW = ow;
            outH = oh;
        }
    }
}
