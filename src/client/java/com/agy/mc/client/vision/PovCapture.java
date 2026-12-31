package com.agy.mc.client.vision;

import com.agy.mc.AgyTerminalMod;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Util;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.Vec3;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

/** Takes a picture of the world as the player sees it or from outside, without the terminal or other screens in front of it. */
public final class PovCapture {
    /** Stays below the limit of the server with room to spare. */
    private static final int MAX_BYTES = 900 * 1024;

    /** After the camera jumped, parts of the world that were never in sight must be built first. They count as done after this long without news. */
    private static final int STEADY_MILLIS = 250;
    private static final int MAX_WAIT_MILLIS = 5000;
    /** Shows the player and hides their hand. Not THIRD_PERSON_BACK, because UnionClef puts its own camera there. */
    private static final CameraType OUTSIDE = CameraType.THIRD_PERSON_FRONT;

    public interface Callback {
        /** Runs on some worker thread. One of the first two is null. */
        void done(byte[] jpeg, String error, int width, int height, List<Marks.Mark> marks);
    }

    /** A camera outside the player. */
    public record View(Vec3 at, Vec3 from) {
        public float yaw() {
            return (float) Math.toDegrees(Math.atan2(from.x - at.x, at.z - from.z));
        }

        public float pitch() {
            return (float) Math.toDegrees(Math.atan2(from.y - at.y, Math.hypot(at.x - from.x, at.z - from.z)));
        }

        /** Comes closer until it is no longer inside a hill or a wall. */
        View outOfBlocks(BlockGetter level) {
            for (int tenths = 10; tenths > 1; tenths--) {
                Vec3 closer = at.lerp(from, tenths / 10.0);
                if (!level.getBlockState(BlockPos.containing(closer)).isSolidRender()) return new View(at, closer);
            }
            return this;
        }
    }

    /** @param view null for the player's own eyes */
    private record Job(int maxSide, View view, boolean marks, Callback callback) {}

    private static Job waiting;
    private static CameraType cameraBefore;
    private static long since;
    private static long steadySince;
    private static int sections;

    private PovCapture() {}

    /** Asks for the next frame, or for one from outside as soon as everything there is drawn. Call on the client thread. */
    public static void request(Minecraft client, int maxSide, View view, boolean marks, Callback callback) {
        Job old = waiting;
        cancel(client);
        waiting = new Job(maxSide, view == null ? null : view.outOfBlocks(client.level), marks, callback);
        if (view != null) {
            cameraBefore = client.options.getCameraType();
            client.options.setCameraType(OUTSIDE);
            since = steadySince = Util.getMillis();
        }
        if (old != null) old.callback().done(null, "Replaced by a newer capture.", 0, 0, List.of());
    }

    /** Gives the camera back to the player. */
    public static void cancel(Minecraft client) {
        if (view() != null && client.options.getCameraType() == OUTSIDE) client.options.setCameraType(cameraBefore);
        waiting = null;
    }

    /** Where the camera has to be right now, or null for where it always is. */
    public static View view() {
        return waiting == null ? null : waiting.view();
    }

    private static boolean isDrawn(Minecraft client) {
        long now = Util.getMillis();
        int count = client.levelExtractor.countRenderedSections();
        if (count != sections || !client.levelRenderer.hasRenderedAllSections()) steadySince = now;
        sections = count;
        return now - steadySince >= STEADY_MILLIS || now - since >= MAX_WAIT_MILLIS;
    }

    /** Called on the render thread after the world is drawn and before the screens are. */
    public static void onWorldRendered(RenderTarget target) {
        Minecraft client = Minecraft.getInstance();
        Job job = waiting;
        if (job == null || client.level == null || client.player == null || job.view() != null && !isDrawn(client)) return;
        try {
            List<Marks.Mark> marks = job.marks() ? Marks.find(client) : List.of();
            Screenshot.takeScreenshot(target, wholeFactor(target.width, target.height, job.maxSide()),
                    image -> Util.ioPool().execute(() -> encode(image, job.maxSide(), marks, job.callback())));
        } catch (RuntimeException e) {
            AgyTerminalMod.LOGGER.warn("Could not capture the view", e);
            job.callback().done(null, "The game could not capture the view: " + e.getMessage(), 0, 0, List.of());
        } finally {
            cancel(client);
        }
    }

    /** The largest whole number the game can shrink by without going below the wanted size. */
    static int wholeFactor(int width, int height, int maxSide) {
        for (int factor = Math.max(width, height) / maxSide; factor > 1; factor--) {
            if (width % factor == 0 && height % factor == 0) return factor;
        }
        return 1;
    }

    private static void encode(NativeImage image, int maxSide, List<Marks.Mark> marks, Callback callback) {
        byte[] jpeg;
        BufferedImage small;
        try (image) {
            BufferedImage full = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            full.setRGB(0, 0, image.getWidth(), image.getHeight(), image.getPixels(), 0, image.getWidth());
            small = shrink(full, maxSide);
            if (!marks.isEmpty()) Marks.draw(small, marks);
            jpeg = jpeg(small, 0.8f);
            if (jpeg.length > MAX_BYTES) jpeg = jpeg(small, 0.5f);
        } catch (IOException | RuntimeException | Error e) { // Error: some systems have no fonts for the marks
            AgyTerminalMod.LOGGER.warn("Could not encode the captured view", e);
            callback.done(null, "The captured view could not be encoded: " + e.getMessage(), 0, 0, List.of());
            return;
        }
        callback.done(jpeg, null, small.getWidth(), small.getHeight(), marks);
    }

    static BufferedImage shrink(BufferedImage image, int maxSide) {
        double scale = (double) maxSide / Math.max(image.getWidth(), image.getHeight());
        if (scale >= 1) return image;
        int width = Math.max(1, (int) Math.round(image.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(image.getHeight() * scale));
        BufferedImage small = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = small.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(image, 0, 0, width, height, null);
        g.dispose();
        return small;
    }

    static byte[] jpeg(BufferedImage image, float quality) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (MemoryCacheImageOutputStream stream = new MemoryCacheImageOutputStream(out)) {
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.setOutput(stream);
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }
}
