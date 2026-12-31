package com.agy.mc.mcp.tools;

import com.google.gson.JsonObject;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Schematics and the view of a build from outside. */
class BuildToolsTest {
    @Test
    void readsTheSizeOfOldAndNewSchematics(@TempDir Path folder) throws Exception {
        CompoundTag old = new CompoundTag();
        old.putShort("Width", (short) 40000); // unsigned
        old.putShort("Height", (short) 5);
        old.putShort("Length", (short) 9);
        old.putByteArray("BlockData", new byte[5000]);
        CompoundTag nested = new CompoundTag();
        nested.put("Schematic", old);
        for (CompoundTag root : new CompoundTag[]{old, nested}) {
            Path file = folder.resolve("house.schem");
            NbtIo.writeCompressed(root, file);
            JsonObject size = WorldTools.describeSchematic("house.schem", file);
            assertEquals("{\"name\":\"house.schem\",\"sizeX\":40000,\"sizeY\":5,\"sizeZ\":9}", size.toString());
        }
        Path junk = Files.writeString(folder.resolve("notes.txt"), "not a schematic");
        assertTrue(WorldTools.describeSchematic("notes.txt", junk).has("size"));
        NbtIo.writeCompressed(new CompoundTag(), junk);
        assertTrue(WorldTools.describeSchematic("notes.txt", junk).has("size"));
    }

    @Test
    void theCameraStandsOnTheAskedSideAndAbove() {
        Vec3 place = new Vec3(100, 64, -100);
        Vec3 north = VisionTools.cameraFor(place, "north", 20);
        assertEquals(20, north.distanceTo(place), 0.001);
        assertEquals(100, north.x, 0.001);
        assertEquals(74, north.y, 0.001); // 30 degrees up
        assertTrue(north.z < -100);
        Vec3 southWest = VisionTools.cameraFor(place, "South-West", 20);
        assertTrue(southWest.x < 100 && southWest.z > -100);
        Vec3 above = VisionTools.cameraFor(place, "above", 20);
        assertEquals(84, above.y, 0.01);
        assertThrows(IllegalArgumentException.class, () -> VisionTools.cameraFor(place, "left", 20));
    }
}
