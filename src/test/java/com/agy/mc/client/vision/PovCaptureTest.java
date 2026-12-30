package com.agy.mc.client.vision;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.*;

class PovCaptureTest {

    @Test
    void shrinksInWholeStepsFirstBecauseTheGameRejectsOthers() {
        assertEquals(2, PovCapture.wholeFactor(1920, 1080, 768));
        assertEquals(5, PovCapture.wholeFactor(3840, 2160, 768));
        assertEquals(1, PovCapture.wholeFactor(1921, 1081, 768));
        assertEquals(1, PovCapture.wholeFactor(640, 480, 768));
    }

    @Test
    void theResultFitsAndKeepsItsShape() throws Exception {
        BufferedImage small = PovCapture.shrink(new BufferedImage(960, 540, BufferedImage.TYPE_INT_RGB), 768);
        assertEquals(768, small.getWidth());
        assertEquals(432, small.getHeight());
        BufferedImage untouched = new BufferedImage(100, 50, BufferedImage.TYPE_INT_RGB);
        assertSame(untouched, PovCapture.shrink(untouched, 768));

        BufferedImage back = ImageIO.read(new ByteArrayInputStream(PovCapture.jpeg(small, 0.8f)));
        assertEquals(768, back.getWidth());
    }
}
