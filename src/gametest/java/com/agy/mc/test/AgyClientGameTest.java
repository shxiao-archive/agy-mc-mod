package com.agy.mc.test;

import com.agy.mc.AgyTerminalMod;
import com.agy.mc.client.AgyTerminalClient;
import com.agy.mc.client.AgyTerminalScreen;
import com.agy.mc.terminal.TerminalBuffer;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerConnection;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Plays through every kind of tool with a real client on a real dedicated server. Runs the same with and without
 * Baritone (-PwithBaritone). All checks run even if one fails.
 */
public class AgyClientGameTest implements FabricClientGameTest {
    static final Logger LOGGER = LoggerFactory.getLogger("agy-gametest");
    private static final int GROUND = -60; // where feet are in a flat world
    private static final boolean BARITONE = FabricLoader.getInstance().isModLoaded("baritone");

    private final List<String> failures = new ArrayList<>();
    /** What the player and the mobs did during the current check, for when it fails. */
    private final List<String> trace = new ArrayList<>();
    private ClientGameTestContext context;
    private TestDedicatedServerContext server;
    private TestDedicatedServerConnection connection;
    private Mcp mcp;
    private String me;

    private interface Check {
        void run() throws Exception;
    }

    @Override
    public void runTest(ClientGameTestContext context) {
        this.context = context;
        Properties properties = new Properties();
        properties.setProperty("level-type", "minecraft:flat");
        properties.setProperty("generate-structures", "false");
        properties.setProperty("spawn-protection", "0");
        properties.setProperty("view-distance", "6");
        try (TestDedicatedServerContext s = context.worldBuilder().createServer(properties)) {
            server = s;
            for (String rule : List.of("spawn_mobs", "advance_time", "advance_weather", "natural_health_regeneration")) {
                command("gamerule " + rule + " false");
            }
            command("gamerule keep_inventory true");
            command("time set noon");
            try (TestDedicatedServerConnection c = s.connect()) {
                connection = c;
                c.waitForChunksDownload();
                me = onServer(p -> p.getName().getString());
                mcp = new Mcp(context, me);
                everything();
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError(failures.size() + " checks failed:\n" + String.join("\n", failures));
        }
        LOGGER.info("ALL CHECKS PASSED (Baritone: {})", BARITONE);
    }

    private void everything() {
        check("the overview shows the player, dangers and the client", () -> {
            command("fill 3 -61 2 3 -61 2 lava");
            command("setblock 2 -60 -2 crafting_table");
            JsonObject state = ok("get_situational_state", "{}");
            expect(state.toString(), state.get("health").getAsString().startsWith("20") && state.getAsJsonArray("dangers").toString().contains("lava")
                    && state.getAsJsonObject("usefulBlocks").has("minecraft:crafting_table"));
            expect("client: " + state.get("client"), state.get("client").isJsonObject());
        });

        check("walk_to goes around a wall", () -> {
            command("fill 4 -60 -4 4 -58 4 stone");
            JsonObject out = ok("walk_to", "{\"x\":8.5,\"z\":0.5}");
            expect(out.toString(), distanceTo(8.5, GROUND, 0.5) < 2);
            expectBlock(4, GROUND, 0, "stone");
            expect(out.toString(), out.get("engine").getAsString().equals(BARITONE ? "baritone" : "built-in"));
        });

        check("walk_to climbs a ladder and opens a door", () -> {
            command("fill 6 -60 -1 9 -56 2 stone");
            command("fill 5 -60 0 5 -56 0 ladder[facing=west]");
            JsonObject up = ok("walk_to", "{\"x\":7.5,\"y\":-55,\"z\":0.5,\"maxSeconds\":30}");
            expect("up: " + up, distanceTo(7.5, -55, 0.5) < 2);

            reset();
            command("fill 4 -60 -8 4 -58 8 stone");
            command("setblock 4 -60 0 oak_door[half=lower,facing=east]");
            command("setblock 4 -59 0 oak_door[half=upper,facing=east]");
            JsonObject through = ok("walk_to", "{\"x\":8.5,\"z\":0.5,\"maxSeconds\":30}");
            expect("door: " + through, distanceTo(8.5, GROUND, 0.5) < 2);
        });

        check("walk_to says so when there is no way, and leaves the walls alone", () -> {
            command("fill 6 -60 -3 12 -57 3 stone hollow");
            JsonObject out = json("walk_to", "{\"x\":9.5,\"y\":-60,\"z\":0.5,\"maxSeconds\":15}");
            expect(out.toString(), distanceTo(9.5, GROUND, 0.5) > 2 && !out.toString().contains("\"arrived\":true"));
            expectBlock(6, GROUND, 0, "stone");
        });

        check("a running walk stops on stop_player_control", () -> {
            ok("walk_to", "{\"x\":40.5,\"z\":0.5,\"waitForArrival\":false}");
            context.waitTicks(30);
            ok("stop_player_control", "{}");
            context.waitTicks(10);
            Vec3 stopped = onServer(ServerPlayer::position);
            context.waitTicks(20);
            expect("moved before the stop: " + stopped, stopped.x > 2 && stopped.x < 35);
            expect("still moving", onServer(ServerPlayer::position).distanceTo(stopped) < 0.1);
        });

        check("move_player still holds keys for the asked time", () -> {
            ok("look_at", "{\"yaw\":0,\"pitch\":0}");
            ok("move_player", "{\"forward\":true,\"durationTicks\":20}");
            expect("moved " + onServer(ServerPlayer::position), onServer(ServerPlayer::getZ) > 2);
        });

        check("holding attack digs without any screen open", () -> {
            command("setblock 0 -60 2 dirt");
            command("setblock 0 -59 2 dirt");
            ok("look_at", "{\"x\":0.5,\"y\":-58.5,\"z\":2.5}");
            ok("player_action", "{\"action\":\"attack\",\"trigger\":\"continuous\",\"durationTicks\":60}");
            context.waitTicks(70);
            expectBlock(0, -59, 2, "air");
        });

        check("mine_block walks up and takes the right tool", () -> {
            give("iron_pickaxe", 1);
            command("item replace entity " + me + " hotbar.0 with stick");
            command("item replace entity " + me + " inventory.3 with iron_pickaxe");
            command("setblock 10 -60 0 iron_ore");
            ok("mine_block", "{\"x\":10,\"y\":-60,\"z\":0}");
            expectBlock(10, GROUND, 0, "air");
        });

        check("collect_resource gathers logs with the client digging", () -> {
            give("iron_axe", 1);
            command("fill 6 -60 2 6 -58 2 oak_log");
            command("fill 9 -60 -3 9 -59 -3 oak_log");
            JsonObject out = ok("collect_resource", "{\"resource\":\"wood\",\"count\":4}");
            expect(out.toString(), count("oak_log") >= 4);
            expect(out.toString(), out.getAsJsonObject("collected").get("minecraft:oak_log").getAsInt() >= 4);
        });

        check("collect_resource refuses ore without a fitting tool", () -> {
            command("setblock 5 -60 0 diamond_ore");
            expectError("collect_resource", "{\"resource\":\"diamond\",\"count\":1}", "tool");
        });

        check("craft_item works by hand, at a table, and names what is missing", () -> {
            give("oak_log", 3);
            ok("craft_item", "{\"item\":\"oak_planks\",\"count\":12}");
            ok("craft_item", "{\"item\":\"stick\",\"count\":4}");
            expect("planks " + count("oak_planks") + " sticks " + count("stick"), count("oak_planks") == 10 && count("stick") == 4 && count("oak_log") == 0);
            expectError("craft_item", "{\"item\":\"wooden_pickaxe\"}", "crafting");
            command("setblock 6 -60 3 crafting_table");
            ok("craft_item", "{\"item\":\"wooden_pickaxe\"}");
            expect("pickaxe", count("wooden_pickaxe") == 1 && count("oak_planks") == 7 && count("stick") == 2);
            expectError("craft_item", "{\"item\":\"diamond_pickaxe\"}", "diamond");
            expect("nothing was used up", count("stick") == 2);
        });

        check("smelt_item loads the furnace, waits and takes the result", () -> {
            command("setblock 6 -60 0 furnace");
            give("raw_iron", 3);
            give("coal", 2);
            JsonObject out = ok("smelt_item", "{\"item\":\"iron_ingot\",\"count\":2,\"maxSeconds\":40}");
            expect(out.toString(), count("iron_ingot") == 2 && count("raw_iron") == 1 && count("coal") == 1);
        });

        check("manage_container looks, stores and takes", () -> {
            command("setblock 7 -60 0 chest");
            command("item replace block 7 -60 0 container.4 with diamond 5");
            give("cobblestone", 40);
            JsonObject seen = ok("manage_container", "{}");
            expect(seen.toString(), seen.toString().contains("minecraft:diamond"));
            ok("manage_container", "{\"action\":\"withdraw\",\"items\":\"diamond\",\"count\":3}");
            ok("manage_container", "{\"action\":\"deposit\",\"items\":\"cobblestone\"}");
            expect("diamonds " + count("diamond") + " cobble " + count("cobblestone"), count("diamond") == 3 && count("cobblestone") == 0);
            expect("in the chest", ok("manage_container", "{}").toString().contains("minecraft:cobblestone"));
        });

        check("engage_combat kills two zombies and survives", () -> {
            command("item replace entity " + me + " inventory.0 with iron_sword");
            command("item replace entity " + me + " armor.chest with iron_chestplate");
            for (int z : new int[]{-3, 3}) {
                command("summon zombie 8 -60 " + z + " {equipment:{head:{id:\"minecraft:iron_helmet\"}}}");
            }
            JsonObject out = ok("engage_combat", "{\"entityType\":\"zombie\",\"kills\":2,\"maxSeconds\":45}");
            context.waitTicks(25);
            expect(out.toString(), mobs("zombie") == 0 && onServer(ServerPlayer::getHealth) > 6);
        });

        check("engage_combat keeps away from a creeper about to blow up", () -> {
            command("item replace entity " + me + " hotbar.0 with iron_sword");
            command("summon creeper 7 -60 0");
            JsonObject out = ok("engage_combat", "{\"entityType\":\"creeper\",\"maxSeconds\":45}");
            expect(out + " health " + onServer(ServerPlayer::getHealth), mobs("creeper") == 0 && onServer(ServerPlayer::getHealth) > 6);
        });

        check("reflexes do nothing during manual play unless asked to", () -> {
            give("bread", 5);
            onServer(p -> {
                p.getFoodData().setFoodLevel(8);
                return null;
            });
            context.waitTicks(80);
            expect("ate by itself", count("bread") == 5);
            expect("bad mode", mcp.call("configure_reflexes", "{\"mode\":\"berserk\"}").isError());
            JsonObject on = ok("configure_reflexes", "{\"mode\":\"always\"}");
            expect(on.toString(), on.toString().contains("always"));
            waitUntil("eats", () -> count("bread") < 5 && onServer(p -> p.getFoodData().getFoodLevel()) > 8, 200);
        });

        check("reflexes get the player out of lava", () -> {
            ok("configure_reflexes", "{\"mode\":\"always\"}");
            command("effect give " + me + " fire_resistance 60 0 true");
            command("fill -1 -61 -1 1 -61 1 lava");
            command("tp " + me + " 0.5 -61 0.5");
            waitUntil("leaves the lava", () -> !onServer(p -> p.isInLava()), 200);
            waitUntil("stands outside", () -> onServer(p -> p.onGround() && !p.isInLava()), 100);
        });

        check("reflexes come up for air", () -> {
            ok("configure_reflexes", "{\"mode\":\"always\"}");
            command("fill -4 -63 -4 4 -61 4 water");
            command("fill -5 -60 -5 5 -56 5 glass outline");
            command("fill -4 -60 -4 4 -58 4 water"); // one block of air is left under the roof
            onServer(p -> {
                p.setAirSupply(40);
                return null;
            });
            waitUntil("breathes", () -> onServer(p -> p.getAirSupply() > 100), 300);
        });

        check("reflexes hit back", () -> {
            ok("configure_reflexes", "{\"mode\":\"always\"}");
            command("item replace entity " + me + " hotbar.4 with diamond_sword");
            command("summon zombie 2 -60 2 {equipment:{head:{id:\"minecraft:iron_helmet\"}}}");
            waitUntil("kills the zombie", () -> mobs("zombie") == 0, 400);
        });

        check("capture_pov returns a picture of the world", () -> {
            command("fill 6 -60 -3 6 -56 3 gold_block");
            ok("look_at", "{\"x\":6.5,\"y\":-58,\"z\":0.5}");
            connection.waitForChunksRender();
            Mcp.Result shot = mcp.call("capture_pov", "{\"maxWidth\":512}");
            expect(shot.text(), !shot.isError() && shot.imageBase64() != null);
            byte[] jpeg = Base64.getDecoder().decode(shot.imageBase64());
            Files.write(Path.of("capture_pov.jpg"), jpeg);
            var image = javax.imageio.ImageIO.read(new ByteArrayInputStream(jpeg));
            expect(image.getWidth() + "x" + image.getHeight(), Math.max(image.getWidth(), image.getHeight()) <= 512);
            int middle = image.getRGB(image.getWidth() / 2, image.getHeight() / 3);
            expect("should be golden: " + Integer.toHexString(middle), (middle >> 16 & 255) > (middle & 255) + 40);
            expect(shot.text(), shot.text().contains("gold_block"));
        });

        check("events are recorded, and pushed only when turned on", () -> {
            long before = ok("get_recent_events", "{}").get("lastSeq").getAsLong();
            CompletableFuture<Mcp.Result> waiting = mcp.start("get_recent_events", "{\"since\":" + before + ",\"types\":\"damaged\",\"waitSeconds\":20}");
            context.waitTicks(5);
            command("damage " + me + " 3 minecraft:generic");
            Mcp.Result news = mcp.await(waiting);
            expect(news.text(), news.text().contains("damaged") && news.text().contains("\"terminalPush\":false"));
            expect("on", ok("watch_events", "{\"enabled\":true}").get("terminalPush").getAsBoolean());
            expect("on", AgyTerminalMod.getNotifier().isEnabled(onServer(ServerPlayer::getUUID)));
            expect("off", !ok("watch_events", "{\"enabled\":false}").get("terminalPush").getAsBoolean());
        });

        check("the terminal, moving behind it, and auto mode typing into it", () -> {
            if (!Files.isExecutable(Path.of("/bin/cat"))) return; // stands in for agy: it repeats each line after Enter
            AgyTerminalMod.getConfig().agyMode = "local";
            AgyTerminalMod.getConfig().agyCommand = "/bin/cat";
            command("op " + me);
            context.runOnClient(client -> client.player.connection.sendCommand("agy"));
            context.waitForScreen(AgyTerminalScreen.class);
            waitUntil("runs", AgyTerminalClient::isSessionRunning, 200);
            context.getInput().typeChars("hello");
            context.getInput().pressKey(InputConstants.KEY_RETURN);
            waitUntil("answers", () -> terminalText().split("hello", -1).length == 3, 100);

            ok("walk_to", "{\"x\":6.5,\"z\":0.5}");
            expect("walked", distanceTo(6.5, GROUND, 0.5) < 2);
            Mcp.Result shot = mcp.call("capture_pov", "{}");
            expect(shot.text(), !shot.isError());
            Files.write(Path.of("capture_pov_behind_terminal.jpg"), Base64.getDecoder().decode(shot.imageBase64()));

            command("damage " + me + " 1 minecraft:generic");
            context.waitTicks(40);
            expect("pushed although it is off", !terminalText().contains("[Minecraft event]"));
            ok("watch_events", "{\"enabled\":true}");
            command("damage " + me + " 1 minecraft:generic");
            waitUntil("types the event and presses Enter", () -> terminalText().split("\\[Minecraft event] damaged", -1).length == 3, 400);
            context.takeScreenshot("terminal");
            ok("watch_events", "{\"enabled\":false}");
            context.runOnClient(client -> {
                client.player.connection.sendCommand("agy stop");
                client.gui.setScreen(null);
            });
            command("deop " + me);
        });

        check("follow_entity follows until stopped", () -> {
            command("summon armor_stand 9 -60 0");
            ok("follow_entity", "{\"entityType\":\"minecraft:armor_stand\"}");
            waitUntil("gets near", () -> distanceTo(9, GROUND, 0) < 4.5, 200);
            ok("stop_player_control", "{}");
        });

        if (BARITONE) baritone();
        else withoutBaritone();
    }

    private void withoutBaritone() {
        check("baritone tools fall back or say what is missing", () -> {
            JsonObject out = ok("baritone_goto", "{\"x\":8.5,\"z\":0.5}");
            expect(out.toString(), distanceTo(8.5, GROUND, 0.5) < 2.5);
            command("setblock 8 -60 4 dirt");
            ok("baritone_mine", "{\"blocks\":\"minecraft:dirt\",\"count\":1}");
            expect("dirt " + count("dirt"), count("dirt") == 1);
            expectError("baritone_farm", "{}", "Baritone");
            expectError("baritone_command", "{\"command\":\"help\"}", "Baritone");
            ok("baritone_status", "{}");
            ok("baritone_cancel", "{}");
        });
    }

    private void baritone() {
        check("baritone_goto digs through where walk_to does not", () -> {
            give("diamond_pickaxe", 1);
            command("fill 5 -60 -6 11 -56 6 stone hollow");
            command("setblock 8 -60 0 air");
            JsonObject out = ok("baritone_goto", "{\"x\":8.5,\"y\":-60,\"z\":0.5,\"waitSeconds\":40}");
            expect(out.toString(), distanceTo(8.5, GROUND, 0.5) < 2);
        });

        check("baritone_mine digs down to an ore nobody can see", () -> {
            give("diamond_pickaxe", 1);
            command("setblock 6 -63 2 diamond_ore");
            JsonObject out = ok("baritone_mine", "{\"blocks\":\"minecraft:diamond_ore\",\"count\":1,\"waitSeconds\":40}");
            expect(out.toString(), count("diamond") == 1);
        });

        check("baritone_command, status and cancel", () -> {
            JsonObject version = ok("baritone_command", "{\"command\":\"version\"}");
            expect(version.toString(), version.toString().contains("ersion"));
            ok("baritone_goto", "{\"x\":60,\"z\":0,\"waitSeconds\":1}");
            JsonObject busy = ok("baritone_status", "{}");
            LOGGER.info("busy: {}", busy);
            ok("baritone_cancel", "{}");
            context.waitTicks(20);
            Vec3 stopped = onServer(ServerPlayer::position);
            context.waitTicks(20);
            expect("still moving", onServer(ServerPlayer::position).distanceTo(stopped) < 0.1);
        });

        check("baritone_farm harvests", () -> {
            command("fill 3 -61 -1 5 -61 1 farmland[moisture=7]");
            command("fill 3 -60 -1 5 -60 1 wheat[age=7]");
            ok("baritone_farm", "{\"range\":10,\"waitSeconds\":15}");
            waitUntil("wheat", () -> count("wheat") > 0, 200);
            ok("baritone_cancel", "{}");
        });

        check("baritone_explore starts and stops", () -> {
            ok("baritone_explore", "{\"waitSeconds\":3}");
            context.waitTicks(40);
            expect("moved", onServer(ServerPlayer::position).distanceTo(new Vec3(0.5, GROUND, 0.5)) > 1);
            ok("stop_player_control", "{}");
        });
    }

    private static String terminalText() {
        StringBuilder text = new StringBuilder();
        for (TerminalBuffer.Cell[] line : AgyTerminalClient.getBuffer().snapshot().visibleRows()) {
            for (TerminalBuffer.Cell cell : line) text.appendCodePoint(cell.codePoint);
        }
        return text.toString();
    }

    private void check(String name, Check check) {
        String only = System.getProperty("agy.test.only");
        if (only != null && !name.matches(".*(" + only + ").*")) return;
        LOGGER.info("--- {}", name);
        long start = System.currentTimeMillis();
        try {
            reset();
            trace.clear();
            mcp.watcher = this::watch;
            check.run();
            LOGGER.info("PASS {} ({} ms)", name, System.currentTimeMillis() - start);
            if (only != null) LOGGER.info("What happened:\n{}", String.join("\n", trace));
        } catch (Exception | AssertionError e) {
            LOGGER.error("FAIL {} ({} ms)", name, System.currentTimeMillis() - start, e);
            LOGGER.info("What happened before:\n{}", String.join("\n", trace));
            failures.add(name + ": " + e.getMessage());
            context.takeScreenshot("failed-" + failures.size());
        }
    }

    private void watch() {
        trace.add(onServer(p -> {
            StringBuilder line = new StringBuilder(String.format("%.2f %.2f %.2f yaw %.0f hp %.1f %s%s", p.getX(), p.getY(), p.getZ(), p.getYRot(),
                    p.getHealth(), p.getMainHandItem().getItem(), p.onGround() ? "" : " air"));
            for (Entity e : p.level().getEntities(p, p.getBoundingBox().inflate(16), e -> e instanceof Mob)) {
                line.append(String.format(" | %s %.2f %.2f %.2f hp %.1f", e.getName().getString(), e.getX(), e.getY(), e.getZ(), ((Mob) e).getHealth()));
            }
            return line.toString();
        }));
    }

    private void reset() {
        if (context.computeOnClient(client -> client.player.isDeadOrDying())) {
            context.runOnClient(client -> client.player.respawn());
            context.waitFor(client -> client.player != null && client.player.isAlive());
            context.waitTicks(20);
        }
        mcp.watcher = () -> { };
        mcp.call("stop_player_control", "{}");
        mcp.call("configure_reflexes", "{\"mode\":\"auto\"}");
        command("kill @e[type=!player]");
        for (int y : new int[]{-60, -50}) command("fill -20 " + y + " -20 20 " + (y + 9) + " 20 air");
        command("fill -20 -61 -20 20 -61 20 grass_block");
        command("fill -20 -63 -20 20 -62 20 dirt");
        command("kill @e[type=item]");
        command("clear " + me);
        command("effect clear " + me);
        command("gamemode survival " + me);
        command("tp " + me + " 0.5 -60 0.5 0 0");
        onServer(p -> {
            p.setHealth(20);
            p.getFoodData().setFoodLevel(20);
            p.clearFire();
            p.setAirSupply(p.getMaxAirSupply());
            return null;
        });
        context.waitTicks(10);
    }

    private JsonObject ok(String tool, String args) {
        Mcp.Result result = mcp.call(tool, args);
        expect(tool + " failed: " + result.text(), !result.isError());
        return result.json();
    }

    private JsonObject json(String tool, String args) {
        return mcp.call(tool, args).json();
    }

    private void expectError(String tool, String args, String about) {
        Mcp.Result result = mcp.call(tool, args);
        expect(tool + " should fail and mention " + about + ": " + result.text(), result.isError() && result.text().contains(about));
    }

    private static void expect(String message, boolean condition) {
        if (!condition) throw new AssertionError(message);
    }

    private void expectBlock(int x, int y, int z, String name) {
        String is = server.computeOnServer(s -> BuiltInRegistries.BLOCK.getKey(s.overworld().getBlockState(new BlockPos(x, y, z)).getBlock()).getPath());
        expect("block at " + x + " " + y + " " + z + " is " + is + ", not " + name, is.equals(name));
    }

    private interface Condition {
        boolean isMet();
    }

    private void waitUntil(String what, Condition condition, int ticks) {
        for (int i = 0; i < ticks; i += 5) {
            if (condition.isMet()) return;
            watch();
            context.waitTicks(5);
        }
        throw new AssertionError("Not within " + ticks + " ticks: " + what + "; " + json("get_situational_state", "{}"));
    }

    private <T> T onServer(Function<ServerPlayer, T> read) {
        return server.computeOnServer(s -> read.apply(s.getPlayerList().getPlayers().getFirst()));
    }

    private double distanceTo(double x, double y, double z) {
        return onServer(p -> p.position().distanceTo(new Vec3(x, y, z)));
    }

    private int count(String item) {
        return onServer(p -> {
            int n = 0;
            for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
                var stack = p.getInventory().getItem(i);
                if (BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().equals(item)) n += stack.getCount();
            }
            return n;
        });
    }

    private long mobs(String type) {
        return onServer(p -> p.level().getEntities(p, p.getBoundingBox().inflate(64),
                e -> e.isAlive() && BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().equals(type)).size()).longValue();
    }

    private void give(String item, int count) {
        command("give " + me + " " + item + " " + count);
    }

    private void command(String command) {
        server.runCommand(command);
    }
}
