package com.mangabook.client.gui;

import com.mangabook.MangaBookMod;
import com.mangabook.client.CloudBackendClient;
import com.mangabook.component.MangaBookData;
import com.mangabook.converter.BookStorage;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.BookViewScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.glfw.GLFW;

import javax.imageio.ImageIO;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.sound.sampled.FloatControl;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Smooth in-game MP4 Media Book Player for Mag Book v2.
 * Uses an off-thread look-ahead JPEG prefetch decoder (zero render-thread decode stalls!),
 * direct BGR->ABGR conversion, monotonic nanoTime / audio-clip clock sync, and drag-to-scrub seeking.
 */
public class MediaBookPlayerScreen extends Screen {
    private static final int HEADER_HEIGHT = 28;
    private static final int FOOTER_HEIGHT = 48;
    private static final int PREFETCH_AHEAD = 10;
    private static final int MAX_SUPPORTED_FRAMES = 12000;

    private static final ExecutorService MEDIA_LOADER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MagBook-MediaLoader");
        t.setDaemon(true);
        return t;
    });

    private final MangaBookData bookData;
    private final ItemStack vanillaBookStack;

    private volatile boolean closed = false;
    private volatile boolean loading = true;
    private volatile String statusText = "Loading MP4 video...";
    private volatile int fps = 24;
    private volatile int videoWidth = 480;
    private volatile int videoHeight = 270;
    private volatile byte[][] jpegFrames = null;

    // Off-thread decoded ABGR pixel cache (key = frame index -> int[w*h] in ABGR layout for NativeImage.setPixelABGR)
    private final ConcurrentHashMap<Integer, int[]> decodedCache = new ConcurrentHashMap<>();
    private final Object decoderWakeLock = new Object();
    private Thread decoderThread = null;

    private volatile boolean playing = true;
    private volatile boolean looping = true;
    private volatile boolean muted = false;
    private volatile int currentFrame = 0;
    private int uploadedFrame = -1;
    private long playStartNs = 0L;
    private long pausedOffsetNs = 0L;
    private boolean draggingSeek = false;

    private Clip audioClip = null;
    private NativeImage frameImage = null;
    private DynamicTexture frameTexture = null;
    private Identifier frameTextureId = null;

    private Button playPauseBtn;
    private Button loopBtn;
    private Button muteBtn;

    private int seekX0, seekY0, seekX1, seekY1;

    public MediaBookPlayerScreen(MangaBookData bookData) {
        this(bookData, ItemStack.EMPTY);
    }

    public MediaBookPlayerScreen(MangaBookData bookData, ItemStack vanillaBookStack) {
        super(Component.literal(bookData.title()));
        this.bookData = bookData;
        this.vanillaBookStack = vanillaBookStack == null ? ItemStack.EMPTY : vanillaBookStack;
        loadMediaAsync();
    }

    private void loadMediaAsync() {
        String safeId = BookStorage.sanitizeBookId(bookData.bookId());
        MEDIA_LOADER.submit(() -> {
            try {
                Path mbvFile = BookStorage.getVideoBundleFile(safeId);
                Path wavFile = BookStorage.getAudioFile(safeId);

                if (!Files.isRegularFile(mbvFile) || Files.size(mbvFile) <= 20) {
                    statusText = "Downloading MP4 video from Mag Book v2 cloud...";
                    if (!CloudBackendClient.downloadVideoBundle(safeId)) {
                        statusText = "Video not available on cloud or local disk.";
                        loading = false;
                        return;
                    }
                    CloudBackendClient.downloadAudio(safeId);
                }

                if (closed) return;

                int parsedFps;
                int parsedW;
                int parsedH;
                byte[][] parsedFrames;

                try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(mbvFile), 65536))) {
                    byte[] magic = new byte[4];
                    in.readFully(magic);
                    if (magic[0] != 'M' || magic[1] != 'B' || magic[2] != 'V' || magic[3] != '2') {
                        throw new IOException("Unsupported video bundle format (requires Mag Book v2)");
                    }
                    parsedFps = Math.max(1, Math.min(60, in.readInt()));
                    parsedW = Math.max(16, Math.min(1920, in.readInt()));
                    parsedH = Math.max(16, Math.min(1080, in.readInt()));
                    int count = Math.max(1, Math.min(MAX_SUPPORTED_FRAMES, in.readInt()));
                    parsedFrames = new byte[count][];
                    for (int i = 0; i < count; i++) {
                        int len = in.readInt();
                        if (len <= 0 || len > 4 * 1024 * 1024) {
                            throw new IOException("Corrupted video frame #" + i);
                        }
                        byte[] jb = new byte[len];
                        in.readFully(jb);
                        parsedFrames[i] = jb;
                    }
                }

                if (closed) return;

                // Pre-decode first few frames off-thread BEFORE starting playback so frame 0..5 are instant!
                int prewarm = Math.min(6, parsedFrames.length);
                for (int i = 0; i < prewarm && !closed; i++) {
                    int[] abgr = decodeJpegToAbgr(parsedFrames[i], parsedW, parsedH);
                    if (abgr != null) {
                        decodedCache.put(i, abgr);
                    }
                }

                if (closed) return;

                Clip loadedClip = null;
                if (Files.isRegularFile(wavFile) && Files.size(wavFile) > 44) {
                    try (AudioInputStream ais = AudioSystem.getAudioInputStream(wavFile.toFile())) {
                        Clip clip = AudioSystem.getClip();
                        clip.open(ais);
                        loadedClip = clip;
                    } catch (Exception e) {
                        MangaBookMod.LOGGER.warn("Audio clip load warning for {}: {}", safeId, e.getMessage());
                    }
                }

                final Clip finalClip = loadedClip;
                Minecraft.getInstance().execute(() -> {
                    if (closed) {
                        if (finalClip != null) finalClip.close();
                        return;
                    }
                    this.fps = parsedFps;
                    this.videoWidth = parsedW;
                    this.videoHeight = parsedH;
                    this.jpegFrames = parsedFrames;
                    this.audioClip = finalClip;

                    this.frameImage = new NativeImage(parsedW, parsedH, false);
                    this.frameTextureId = Identifier.fromNamespaceAndPath(
                            MangaBookMod.MOD_ID,
                            "dynamic/video_" + safeId
                    );
                    this.frameTexture = new DynamicTexture(() -> frameTextureId.toString(), frameImage) {
                        {
                            this.sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
                        }

                        @Override
                        public GpuSampler getSampler() {
                            return RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
                        }
                    };
                    Minecraft.getInstance().getTextureManager().register(frameTextureId, frameTexture);

                    startDecoderThread();

                    this.loading = false;
                    this.statusText = "";
                    this.currentFrame = 0;
                    this.uploadedFrame = -1;
                    this.pausedOffsetNs = 0L;
                    this.playing = true;
                    this.playStartNs = System.nanoTime();
                    uploadCachedFrameToGpu(0);
                    syncAudioToCurrentPosition(true);
                    updateButtons();
                });
            } catch (Exception e) {
                MangaBookMod.LOGGER.warn("Failed loading MP4 book {}: {}", safeId, e.getMessage());
                statusText = "Failed to load video: " + e.getMessage();
                loading = false;
            }
        });
    }

    private void startDecoderThread() {
        decoderThread = new Thread(this::decoderLoop, "MagBook-FrameDecoder");
        decoderThread.setDaemon(true);
        decoderThread.setPriority(Thread.NORM_PRIORITY);
        decoderThread.start();
    }

    private void wakeDecoder() {
        synchronized (decoderWakeLock) {
            decoderWakeLock.notifyAll();
        }
    }

    private void decoderLoop() {
        while (!closed) {
            byte[][] frames = this.jpegFrames;
            if (frames == null || frames.length == 0) {
                sleepQuietly(15);
                continue;
            }

            int total = frames.length;
            int cur = Math.max(0, Math.min(total - 1, this.currentFrame));
            int w = this.videoWidth;
            int h = this.videoHeight;

            // Evict old frames outside [cur - 2, cur + PREFETCH_AHEAD + 2] to keep RAM small & GC-free
            decodedCache.keySet().removeIf(idx -> {
                if (looping && cur + PREFETCH_AHEAD >= total && idx < (cur + PREFETCH_AHEAD) % total + 2) {
                    return false;
                }
                return idx < cur - 2 || idx > cur + PREFETCH_AHEAD + 3;
            });

            boolean decodedAny = false;
            for (int offset = 0; offset <= PREFETCH_AHEAD && !closed; offset++) {
                int target = cur + offset;
                if (target >= total) {
                    if (!looping) break;
                    target = target % total;
                }
                // If user seeked while looping, restart prefetch from new cursor immediately
                if (Math.abs(this.currentFrame - cur) > PREFETCH_AHEAD) {
                    break;
                }
                if (!decodedCache.containsKey(target)) {
                    int[] abgr = decodeJpegToAbgr(frames[target], w, h);
                    if (abgr != null) {
                        decodedCache.put(target, abgr);
                    }
                    decodedAny = true;
                }
            }

            if (!decodedAny) {
                synchronized (decoderWakeLock) {
                    try {
                        decoderWakeLock.wait(20);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Fast JPEG decode into packed ABGR int[] (exact NativeImage memory order) off the render thread.
     */
    private static int[] decodeJpegToAbgr(byte[] jpegBytes, int targetW, int targetH) {
        if (jpegBytes == null || jpegBytes.length == 0) return null;
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(jpegBytes));
            if (img == null) return null;
            int w = Math.min(img.getWidth(), targetW);
            int h = Math.min(img.getHeight(), targetH);
            int[] out = new int[targetW * targetH];

            // Fast path for standard JPEG TYPE_3BYTE_BGR (~5x faster than img.getRGB)
            if (img.getType() == BufferedImage.TYPE_3BYTE_BGR
                    && img.getRaster().getDataBuffer() instanceof DataBufferByte dbb
                    && img.getWidth() == targetW) {
                byte[] src = dbb.getData();
                int pixelCount = w * h;
                int si = 0;
                for (int i = 0; i < pixelCount; i++) {
                    int b = src[si++] & 0xFF;
                    int g = src[si++] & 0xFF;
                    int r = src[si++] & 0xFF;
                    out[i] = 0xFF000000 | (b << 16) | (g << 8) | r;
                }
                return out;
            }

            // Fallback path for other BufferedImage color models
            int[] argb = img.getRGB(0, 0, w, h, null, 0, w);
            for (int y = 0; y < h; y++) {
                int srcRow = y * w;
                int dstRow = y * targetW;
                for (int x = 0; x < w; x++) {
                    int px = argb[srcRow + x];
                    int r = (px >> 16) & 0xFF;
                    int g = (px >> 8) & 0xFF;
                    int b = px & 0xFF;
                    out[dstRow + x] = 0xFF000000 | (b << 16) | (g << 8) | r;
                }
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    protected void init() {
        super.init();
        int btnY = this.height - 26;
        int x = 10;

        this.playPauseBtn = this.addRenderableWidget(Button.builder(Component.literal(playing ? "Pause" : "Play"), b -> togglePlayPause())
                .bounds(x, btnY, 54, 20).build());
        x += 58;

        this.addRenderableWidget(Button.builder(Component.literal("Restart"), b -> seekToFrame(0))
                .bounds(x, btnY, 56, 20).build());
        x += 60;

        this.loopBtn = this.addRenderableWidget(Button.builder(Component.literal(looping ? "Loop: ON" : "Loop: OFF"), b -> {
            looping = !looping;
            updateButtons();
        }).bounds(x, btnY, 68, 20).build());
        x += 72;

        this.muteBtn = this.addRenderableWidget(Button.builder(Component.literal(muted ? "Muted" : "Sound"), b -> {
            muted = !muted;
            applyAudioMute();
            if (!muted && playing) {
                syncAudioToCurrentPosition(true);
            }
            updateButtons();
        }).bounds(x, btnY, 56, 20).build());
        x += 60;

        if (!vanillaBookStack.isEmpty()) {
            this.addRenderableWidget(Button.builder(Component.literal("Vanilla"), b -> {
                stopAndReleaseResources();
                BookViewScreen.BookAccess access = BookViewScreen.BookAccess.fromItem(vanillaBookStack);
                this.minecraft.gui.setScreen(new BookViewScreen(access));
            }).bounds(x, btnY, 54, 20).build());
        }

        this.addRenderableWidget(Button.builder(Component.literal("Close"), b -> this.onClose())
                .bounds(this.width - 58, btnY, 48, 20).build());

        updateButtons();
    }

    private void updateButtons() {
        if (playPauseBtn != null) playPauseBtn.setMessage(Component.literal(playing ? "Pause" : "Play"));
        if (loopBtn != null) loopBtn.setMessage(Component.literal(looping ? "Loop: ON" : "Loop: OFF"));
        if (muteBtn != null) muteBtn.setMessage(Component.literal(muted ? "Muted" : "Sound"));
    }

    private void togglePlayPause() {
        if (jpegFrames == null || jpegFrames.length == 0) return;
        if (playing) {
            pausedOffsetNs = getElapsedPlaybackNs();
            playing = false;
            if (audioClip != null && audioClip.isRunning()) {
                audioClip.stop();
            }
        } else {
            long totalNs = getTotalDurationNs();
            if (pausedOffsetNs >= totalNs - 50_000_000L) {
                pausedOffsetNs = 0L;
            }
            playing = true;
            playStartNs = System.nanoTime() - pausedOffsetNs;
            syncAudioToCurrentPosition(true);
            wakeDecoder();
        }
        updateButtons();
    }

    private void seekToFrame(int targetFrame) {
        if (jpegFrames == null || jpegFrames.length == 0) return;
        int clamped = Math.max(0, Math.min(jpegFrames.length - 1, targetFrame));
        currentFrame = clamped;
        pausedOffsetNs = (clamped * 1_000_000_000L) / Math.max(1, fps);
        playStartNs = System.nanoTime() - pausedOffsetNs;
        wakeDecoder();
        uploadCachedFrameToGpu(clamped);
        syncAudioToCurrentPosition(playing);
    }

    private void syncAudioToCurrentPosition(boolean shouldPlay) {
        if (audioClip == null) return;
        try {
            long offsetNs = playing ? Math.max(0L, System.nanoTime() - playStartNs) : pausedOffsetNs;
            long micro = offsetNs / 1000L;
            long clipLen = audioClip.getMicrosecondLength();
            if (clipLen > 0) {
                audioClip.stop();
                audioClip.setMicrosecondPosition(Math.min(micro, Math.max(0L, clipLen - 1000L)));
                applyAudioMute();
                if (shouldPlay && !muted) {
                    audioClip.start();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void applyAudioMute() {
        if (audioClip == null) return;
        try {
            if (audioClip.isControlSupported(FloatControl.Type.MASTER_GAIN)) {
                FloatControl gain = (FloatControl) audioClip.getControl(FloatControl.Type.MASTER_GAIN);
                gain.setValue(muted ? gain.getMinimum() : 0.0f);
            } else if (muted && audioClip.isRunning()) {
                audioClip.stop();
            } else if (!muted && playing && !audioClip.isRunning()) {
                syncAudioToCurrentPosition(true);
            }
        } catch (Exception ignored) {
        }
    }

    private long getTotalDurationNs() {
        if (jpegFrames == null || jpegFrames.length == 0) return 1_000_000_000L;
        return Math.max(100_000_000L, (jpegFrames.length * 1_000_000_000L) / Math.max(1, fps));
    }

    private long getElapsedPlaybackNs() {
        if (!playing) return pausedOffsetNs;
        // Lock video frames to the audio hardware clock when audio is active for rock-solid A/V sync!
        if (audioClip != null && !muted && audioClip.isRunning()) {
            long audioNs = audioClip.getMicrosecondPosition() * 1000L;
            if (audioNs > 0L) {
                playStartNs = System.nanoTime() - audioNs;
                return audioNs;
            }
        }
        return Math.max(0L, System.nanoTime() - playStartNs);
    }

    private void advancePlayback() {
        if (loading || jpegFrames == null || jpegFrames.length == 0) return;

        if (playing && !draggingSeek) {
            long totalNs = getTotalDurationNs();
            long elapsedNs = getElapsedPlaybackNs();
            if (elapsedNs >= totalNs) {
                if (looping) {
                    playStartNs = System.nanoTime();
                    pausedOffsetNs = 0L;
                    currentFrame = 0;
                    syncAudioToCurrentPosition(true);
                    wakeDecoder();
                } else {
                    pausedOffsetNs = totalNs;
                    currentFrame = jpegFrames.length - 1;
                    playing = false;
                    if (audioClip != null && audioClip.isRunning()) audioClip.stop();
                    updateButtons();
                }
            } else {
                int target = (int) ((elapsedNs * fps) / 1_000_000_000L);
                int clamped = Math.max(0, Math.min(jpegFrames.length - 1, target));
                if (clamped != currentFrame) {
                    currentFrame = clamped;
                    wakeDecoder();
                }
            }
        }

        if (currentFrame != uploadedFrame) {
            uploadCachedFrameToGpu(currentFrame);
        }
    }

    private void uploadCachedFrameToGpu(int frameIdx) {
        if (jpegFrames == null || frameImage == null || frameTexture == null) return;
        if (frameIdx < 0 || frameIdx >= jpegFrames.length) return;

        int[] abgr = decodedCache.get(frameIdx);
        if (abgr == null) {
            // If user just jumped via seekbar and decoder hasn't caught up yet, decode on demand only when paused/seeking
            if (!playing || draggingSeek || uploadedFrame < 0) {
                abgr = decodeJpegToAbgr(jpegFrames[frameIdx], videoWidth, videoHeight);
                if (abgr != null) {
                    decodedCache.put(frameIdx, abgr);
                }
            } else {
                // During playback, never stall the render thread — wait 1 render tick for the background decoder!
                wakeDecoder();
                return;
            }
        }
        if (abgr == null) return;

        int w = frameImage.getWidth();
        int h = frameImage.getHeight();
        if (abgr.length < w * h) return;

        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                frameImage.setPixelABGR(x, y, abgr[row + x]);
            }
        }
        frameTexture.upload();
        uploadedFrame = frameIdx;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, this.width, this.height, 0xEE0B0D13);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        this.extractBackground(graphics, mouseX, mouseY, partialTick);
        advancePlayback();

        // Header
        graphics.fill(0, 0, this.width, HEADER_HEIGHT, 0xFF141822);
        graphics.fill(0, HEADER_HEIGHT - 1, this.width, HEADER_HEIGHT, 0xFF2D3548);
        String titleLine = "[MP4] " + bookData.title()
                + (bookData.author() != null && !bookData.author().isBlank() ? "  —  " + bookData.author() : "");
        graphics.centeredText(this.font, titleLine, this.width / 2, 10, 0xFFF5ECE0);

        if (!loading && jpegFrames != null && this.width > 420) {
            String badge = fps + " FPS • " + videoWidth + "x" + videoHeight;
            graphics.text(this.font, badge, this.width - this.font.width(badge) - 10, 10, 0xFF7D8FA8);
        }

        // Video frame viewport
        int areaX = 16;
        int areaY = HEADER_HEIGHT + 10;
        int areaW = Math.max(64, this.width - 32);
        int areaH = Math.max(64, this.height - HEADER_HEIGHT - FOOTER_HEIGHT - 20);

        if (loading || frameTextureId == null || jpegFrames == null) {
            graphics.fill(areaX, areaY, areaX + areaW, areaY + areaH, 0xFF11141E);
            graphics.centeredText(this.font, statusText.isEmpty() ? "Loading video..." : statusText,
                    this.width / 2, areaY + areaH / 2 - 4, 0xFFB8C4D4);
        } else {
            double aspect = (double) videoWidth / Math.max(1, videoHeight);
            int drawH = areaH;
            int drawW = (int) Math.round(drawH * aspect);
            if (drawW > areaW) {
                drawW = areaW;
                drawH = (int) Math.round(drawW / aspect);
            }
            int x0 = areaX + (areaW - drawW) / 2;
            int y0 = areaY + (areaH - drawH) / 2;
            int x1 = x0 + drawW;
            int y1 = y0 + drawH;

            graphics.fill(x0 - 3, y0 - 3, x1 + 3, y1 + 3, 0xFF2A3244);
            graphics.fill(x0, y0, x1, y1, 0xFF000000);
            graphics.blit(frameTextureId, x0, y0, x1, y1, 0.0f, 1.0f, 0.0f, 1.0f);
        }

        // Footer + seekbar
        int footerTop = this.height - FOOTER_HEIGHT;
        graphics.fill(0, footerTop, this.width, this.height, 0xFF141822);
        graphics.fill(0, footerTop, this.width, footerTop + 1, 0xFF2D3548);

        seekX0 = 14;
        seekX1 = this.width - 108;
        seekY0 = footerTop + 7;
        seekY1 = footerTop + 15;

        graphics.fill(seekX0, seekY0, seekX1, seekY1, 0xFF252D3D);
        if (jpegFrames != null && jpegFrames.length > 0) {
            float progress = jpegFrames.length <= 1 ? 1.0f : (float) currentFrame / (jpegFrames.length - 1);
            int fillW = (int) ((seekX1 - seekX0) * Math.max(0f, Math.min(1f, progress)));
            graphics.fill(seekX0, seekY0, seekX0 + fillW, seekY1, 0xFF4CA8FF);
            graphics.fill(seekX0 + fillW - 2, seekY0 - 1, seekX0 + fillW + 2, seekY1 + 1, 0xFFFFFFFF);
        }

        long curSec = (currentFrame / Math.max(1, fps));
        long totSec = (jpegFrames == null ? 0 : jpegFrames.length / Math.max(1, fps));
        String timeStr = String.format(Locale.ROOT, "%02d:%02d / %02d:%02d",
                curSec / 60, curSec % 60, totSec / 60, totSec % 60);
        graphics.text(this.font, timeStr, seekX1 + 10, footerTop + 7, 0xFFD0DAE8);

        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    private void scrubToMouseX(double mx) {
        if (jpegFrames == null || jpegFrames.length == 0) return;
        double ratio = Math.max(0.0, Math.min(1.0, (mx - seekX0) / Math.max(1.0, (seekX1 - seekX0))));
        int target = (int) Math.round(ratio * (jpegFrames.length - 1));
        seekToFrame(target);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        if (super.mouseClicked(event, isDoubleClick)) return true;
        double mx = event.x();
        double my = event.y();
        if (event.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT && jpegFrames != null && jpegFrames.length > 0) {
            if (mx >= seekX0 && mx <= seekX1 && my >= seekY0 - 5 && my <= seekY1 + 5) {
                draggingSeek = true;
                scrubToMouseX(mx);
                return true;
            }
            if (my > HEADER_HEIGHT && my < this.height - FOOTER_HEIGHT) {
                togglePlayPause();
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (draggingSeek) {
            scrubToMouseX(event.x());
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (draggingSeek && event.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            draggingSeek = false;
            syncAudioToCurrentPosition(playing);
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (key == GLFW.GLFW_KEY_SPACE) {
            togglePlayPause();
            return true;
        }
        if (key == GLFW.GLFW_KEY_R) {
            seekToFrame(0);
            return true;
        }
        if (key == GLFW.GLFW_KEY_L) {
            looping = !looping;
            updateButtons();
            return true;
        }
        if (key == GLFW.GLFW_KEY_M) {
            muted = !muted;
            applyAudioMute();
            if (!muted && playing) syncAudioToCurrentPosition(true);
            updateButtons();
            return true;
        }
        if (key == GLFW.GLFW_KEY_LEFT) {
            seekToFrame(currentFrame - fps * 2);
            return true;
        }
        if (key == GLFW.GLFW_KEY_RIGHT) {
            seekToFrame(currentFrame + fps * 2);
            return true;
        }
        return super.keyPressed(event);
    }

    private void stopAndReleaseResources() {
        closed = true;
        wakeDecoder();
        if (decoderThread != null) {
            decoderThread.interrupt();
            decoderThread = null;
        }
        decodedCache.clear();
        if (audioClip != null) {
            try {
                audioClip.stop();
                audioClip.close();
            } catch (Exception ignored) {
            }
            audioClip = null;
        }
        if (frameTextureId != null) {
            try {
                Minecraft.getInstance().getTextureManager().release(frameTextureId);
            } catch (Exception ignored) {
            }
            frameTextureId = null;
        }
        if (frameTexture != null) {
            try {
                frameTexture.close();
            } catch (Exception ignored) {
            }
            frameTexture = null;
            frameImage = null;
        }
    }

    @Override
    public void onClose() {
        stopAndReleaseResources();
        super.onClose();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
