package com.agy.mc.client.vision;

import net.minecraft.world.phys.Vec3;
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
    void theCameraOutsideLooksAtThePlace() {
        Vec3 place = new Vec3(10, -50, 20);
        for (Vec3 from : new Vec3[]{place.add(9, 5, 9), place.add(-9, 5, 0), place.add(0, 9, 0.1), place.add(3, -4, -9)}) {
            PovCapture.View view = new PovCapture.View(place, from);
            Vec3 looks = Vec3.directionFromRotation(view.pitch(), view.yaw());
            assertTrue(looks.distanceTo(place.subtract(from).normalize()) < 0.001, view + " looks to " + looks);
        }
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
