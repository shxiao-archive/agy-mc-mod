package com.agy.mc.client.vision;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.StreamSupport;

/** Numbers for the mobs and players in a picture, so that the model can name the one it means by its uuid. */
public final class Marks {
    private static final int RANGE = 48;
    private static final int MAX = 20;

    /** Its box in the picture, from 0 to 1 in both directions. */
    public record Mark(Entity entity, double left, double top, double right, double bottom) {}

    private Marks() {}

    /** What can be seen in the frame that was just drawn, nearest first. */
    static List<Mark> find(Minecraft client) {
        LocalPlayer player = client.player;
        Vec3 eye = client.gameRenderer.mainCamera().position();
        List<Entity> near = StreamSupport.stream(client.level.entitiesForRendering().spliterator(), false)
                .filter(e -> e != player && e.isPickable() && !e.isInvisibleTo(player) && e.position().closerThan(eye, RANGE))
                .sorted(Comparator.comparingDouble(e -> e.distanceToSqr(eye))).toList();
        List<Mark> marks = new ArrayList<>();
        for (Entity entity : near) {
            boolean hidden = client.level.clip(new ClipContext(eye, entity.getEyePosition(), ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, player))
                    .getType() != HitResult.Type.MISS;
            Mark mark = hidden || marks.size() == MAX ? null : project(client, entity, eye);
            if (mark != null) marks.add(mark);
        }
        return marks;
    }

    private static Mark project(Minecraft client, Entity entity, Vec3 eye) {
        Vec3 drawnAt = entity.getPosition(client.getDeltaTracker().getGameTimeDeltaPartialTick(true));
        AABB box = entity.getBoundingBox().move(drawnAt.subtract(entity.position()));
        Vec3 ahead = new Vec3(client.gameRenderer.mainCamera().forwardVector());
        double left = 1, top = 1, right = 0, bottom = 0;
        for (int corner = 0; corner < 8; corner++) {
            Vec3 at = new Vec3((corner & 1) == 0 ? box.minX : box.maxX, (corner & 2) == 0 ? box.minY : box.maxY, (corner & 4) == 0 ? box.minZ : box.maxZ);
            if (at.subtract(eye).dot(ahead) < 0.1) return null; // partly behind the camera, where the projection means nothing
            Vec3 screen = client.gameRenderer.projectPointToScreen(at); // from -1 to 1, y upwards
            left = Math.min(left, (screen.x + 1) / 2);
            right = Math.max(right, (screen.x + 1) / 2);
            top = Math.min(top, (1 - screen.y) / 2);
            bottom = Math.max(bottom, (1 - screen.y) / 2);
        }
        return left < right && top < bottom ? new Mark(entity, Math.max(0, left), Math.max(0, top), Math.min(1, right), Math.min(1, bottom)) : null;
    }

    public static JsonArray toJson(List<Mark> marks, Entity player) {
        JsonArray list = new JsonArray();
        for (Mark mark : marks) {
            JsonObject out = new JsonObject();
            out.addProperty("mark", list.size() + 1);
            out.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(mark.entity().getType()).toString());
            if (mark.entity() instanceof Player other) out.addProperty("name", other.getName().getString());
            out.addProperty("distance", Math.round(mark.entity().distanceTo(player) * 10) / 10.0);
            out.addProperty("uuid", mark.entity().getStringUUID());
            list.add(out);
        }
        return list;
    }

    static void draw(BufferedImage image, List<Mark> marks) {
        Graphics2D g = image.createGraphics();
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 14));
        g.setStroke(new BasicStroke(1.5f));
        for (int i = marks.size(); i > 0; i--) { // the nearest on top
            Mark mark = marks.get(i - 1);
            int x = (int) (mark.left() * image.getWidth());
            int y = (int) (mark.top() * image.getHeight());
            g.setColor(Color.YELLOW);
            g.drawRect(x, y, (int) (mark.right() * image.getWidth()) - x, (int) (mark.bottom() * image.getHeight()) - y);
            String number = String.valueOf(i);
            int width = g.getFontMetrics().stringWidth(number) + 6;
            int tagY = Math.max(0, y - 17);
            g.fillRect(x, tagY, width, 17);
            g.setColor(Color.BLACK);
            g.drawString(number, x + 3, tagY + 14);
        }
        g.dispose();
    }
}
