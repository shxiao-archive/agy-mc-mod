package com.agy.mc.client.vision;

import com.agy.mc.AgyTerminalMod;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.util.Util;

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

/** Takes a picture of the world as the player sees it, without the terminal or other screens in front of it. */
public final class PovCapture {
    /** Stays below the limit of the server with room to spare. */
    private static final int MAX_BYTES = 900 * 1024;

    public interface Callback {
        /** Runs on some worker thread. One of the first two is null. */
        void done(byte[] jpeg, String error, int width, int height);
    }

    private static volatile Callback waiting;
    private static int maxSide;

    private PovCapture() {}

    /** Asks for the next frame. */
    public static void request(int maxSide, Callback callback) {
        Callback old = waiting;
        PovCapture.maxSide = maxSide;
        waiting = callback;
        if (old != null) old.done(null, "Replaced by a newer capture.", 0, 0);
    }

    /** Called on the render thread after the world is drawn and before the screens are. */
    public static void onWorldRendered(RenderTarget target) {
        Callback callback = waiting;
        if (callback == null || Minecraft.getInstance().level == null) return;
        waiting = null;
        int side = maxSide;
        try {
            Screenshot.takeScreenshot(target, wholeFactor(target.width, target.height, side),
                    image -> Util.ioPool().execute(() -> encode(image, side, callback)));
        } catch (RuntimeException e) {
            AgyTerminalMod.LOGGER.warn("Could not capture the view", e);
            callback.done(null, "The game could not capture the view: " + e.getMessage(), 0, 0);
        }
    }

    /** The largest whole number the game can shrink by without going below the wanted size. */
    static int wholeFactor(int width, int height, int maxSide) {
        for (int factor = Math.max(width, height) / maxSide; factor > 1; factor--) {
            if (width % factor == 0 && height % factor == 0) return factor;
        }
        return 1;
    }

    private static void encode(NativeImage image, int maxSide, Callback callback) {
        byte[] jpeg;
        BufferedImage small;
        try (image) {
            BufferedImage full = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            full.setRGB(0, 0, image.getWidth(), image.getHeight(), image.getPixels(), 0, image.getWidth());
            small = shrink(full, maxSide);
            jpeg = jpeg(small, 0.8f);
            if (jpeg.length > MAX_BYTES) jpeg = jpeg(small, 0.5f);
        } catch (IOException | RuntimeException e) {
            AgyTerminalMod.LOGGER.warn("Could not encode the captured view", e);
            callback.done(null, "The captured view could not be encoded: " + e.getMessage(), 0, 0);
            return;
        }
        callback.done(jpeg, null, small.getWidth(), small.getHeight());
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
