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
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Plays through every kind of tool with a real client on a real dedicated server. What needs UnionClef (-PwithUnionClef) or
 * WorldEdit runs only when that mod is there. All checks run even if one fails.
 */
public class AgyClientGameTest implements FabricClientGameTest {
    static final Logger LOGGER = LoggerFactory.getLogger("agy-gametest");
    private static final int GROUND = -60; // where feet are in a flat world
    private static final boolean UNIONCLEF = FabricLoader.getInstance().isModLoaded("altoclef");
    private static final boolean WORLDEDIT = FabricLoader.getInstance().isModLoaded("worldedit");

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
        LOGGER.info("ALL CHECKS PASSED (UnionClef: {}, WorldEdit: {})", UNIONCLEF, WORLDEDIT);
    }

    private void everything() {
        check("the overview shows the player, dangers and the client", () -> {
            command("fill 3 -61 2 3 -61 2 lava");
            command("setblock 2 -60 -2 crafting_table");
            JsonObject state = ok("get_situational_state", "{}");
            expect(state.toString(), state.get("health").getAsString().startsWith("20") && state.getAsJsonArray("dangers").toString().contains("lava")
                    && state.getAsJsonObject("usefulBlocks").has("minecraft:crafting_table"));
            JsonObject client = state.getAsJsonObject("client");
            expect(client.toString(), client.has("agyTerminal") && client.get("unionclef").isJsonObject() == UNIONCLEF);
        });

        check("move_player still holds keys for the asked time", () -> {
            ok("look_at", "{\"yaw\":0,\"pitch\":0}");
            ok("move_player", "{\"forward\":true,\"durationTicks\":20}");
            expect("moved " + onServer(ServerPlayer::position), onServer(ServerPlayer::getZ) > 2);
        });

        check("manage_container looks, stores and takes", () -> {
            int x = UNIONCLEF ? 7 : 3; // walking there needs UnionClef
            command("setblock " + x + " -60 0 chest");
            command("item replace block " + x + " -60 0 container.4 with diamond 5");
            give("cobblestone", 40);
            JsonObject seen = ok("manage_container", "{}");
            expect(seen.toString(), seen.toString().contains("minecraft:diamond"));
            ok("manage_container", "{\"action\":\"withdraw\",\"items\":\"diamond\",\"count\":3}");
            ok("manage_container", "{\"action\":\"deposit\",\"items\":\"cobblestone\"}");
            expect("diamonds " + count("diamond") + " cobble " + count("cobblestone"), count("diamond") == 3 && count("cobblestone") == 0);
            expect("in the chest", ok("manage_container", "{}").toString().contains("minecraft:cobblestone"));
        });

        check("capture_pov returns a picture of the world", () -> {
            command("fill 6 -60 -3 6 -56 3 gold_block");
            ok("look_at", "{\"x\":6.5,\"y\":-58,\"z\":0.5}");
            context.waitTicks(10);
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

        check("capture_pov looks at a build from outside, and only the camera moves", () -> {
            command("fill 8 -60 -2 12 -57 2 gold_block");
            command("fill 8 -56 -2 12 -56 2 diamond_block");
            expectError("capture_pov", "{\"x\":10.5,\"y\":-58,\"z\":0.5}", "only for ops");
            command("op " + me);
            expectError("capture_pov", "{\"x\":100,\"y\":-58,\"z\":0.5}", "Go closer");
            expectError("capture_pov", "{\"side\":\"north\"}", "x");
            Vec3 before = onServer(ServerPlayer::position);
            for (String side : List.of("south_east", "north_west", "above")) {
                Mcp.Result shot = mcp.call("capture_pov", "{\"x\":10.5,\"y\":-58,\"z\":0.5,\"distance\":14,\"side\":\"" + side + "\"}");
                var image = picture(shot, "capture_pov_" + side + ".jpg");
                int middle = image.getRGB(image.getWidth() / 2, image.getHeight() / 2);
                int red = middle >> 16 & 255, blue = middle & 255;
                expect(side + " shows " + Integer.toHexString(middle), side.equals("above") ? blue > red + 40 : red > blue + 40);
                expect(shot.text(), shot.text().contains("outside the player") && !shot.text().contains("lookingAt"));
            }
            expect("moved", onServer(ServerPlayer::position).distanceTo(before) < 0.01 && onServer(ServerPlayer::getYRot) == 0);
            expect("the camera is not back", context.computeOnClient(client -> client.options.getCameraType().isFirstPerson()
                    && client.gameRenderer.mainCamera().position().distanceTo(client.player.getEyePosition()) < 0.1));
            command("deop " + me);
        });

        check("capture_pov numbers what can be seen", () -> {
            command("fill -8 -60 9 -4 -57 9 stone");
            for (String at : List.of("0 -60 5", "3 -60 7", "-6 -60 12", "0 -60 -5")) command("summon cow " + at + " {NoAI:1b}"); // one is behind the wall, one behind the player
            ok("look_at", "{\"yaw\":0,\"pitch\":10}");
            context.waitTicks(20);
            Mcp.Result shot = mcp.call("capture_pov", "{\"marks\":true}");
            var image = picture(shot, "capture_pov_marks.jpg");
            var marks = shot.json().getAsJsonArray("marks");
            String nearest = onServer(p -> p.level().getEntities(p, p.getBoundingBox().inflate(5), e -> e.getZ() > 0).getFirst().getStringUUID());
            expect(shot.text(), marks.size() == 2 && marks.get(0).getAsJsonObject().get("uuid").getAsString().equals(nearest));
            int yellow = 0;
            for (int x = 0; x < image.getWidth(); x++) {
                for (int y = 0; y < image.getHeight(); y++) {
                    int rgb = image.getRGB(x, y);
                    if ((rgb >> 16 & 255) > 200 && (rgb >> 8 & 255) > 200 && (rgb & 255) < 90) yellow++;
                }
            }
            expect("yellow pixels: " + yellow, yellow > 200);
        });

        check("waypoints and the contents of chests are remembered", () -> {
            command("setblock 1 -60 2 chest[type=left,facing=north]");
            command("setblock 2 -60 2 chest[type=right,facing=north]");
            command("item replace block 1 -60 2 container.0 with diamond 5");
            command("item replace block 2 -60 2 container.0 with diamond 2");
            command("setblock -2 -60 1 barrel");
            command("item replace block -2 -60 1 container.0 with iron_ingot 9");
            for (int x : new int[]{1, 2, -2}) ok("manage_container", "{\"x\":" + x + ",\"y\":-60,\"z\":" + (x < 0 ? 1 : 2) + "}");
            JsonObject diamonds = ok("find_stored_items", "{\"item\":\"diamond\"}");
            expect("a double chest is one: " + diamonds, diamonds.get("totalItems").getAsInt() == 7 && diamonds.get("found").getAsInt() == 1);
            ok("manage_container", "{\"x\":-2,\"y\":-60,\"z\":1,\"action\":\"withdraw\",\"items\":\"iron_ingot\",\"count\":4}");
            expect("after taking some", ok("find_stored_items", "{\"item\":\"minecraft:iron_ingot\"}").get("totalItems").getAsInt() == 5);
            command("setblock -2 -60 1 air");
            expect("a broken barrel", ok("find_stored_items", "{\"item\":\"iron\"}").get("found").getAsInt() == 0);

            ok("manage_waypoints", "{\"action\":\"save\",\"name\":\"家 Home\",\"note\":\"bed and chests\"}");
            ok("manage_waypoints", "{\"action\":\"save\",\"name\":\"Nether portal\",\"x\":30,\"y\":-60,\"z\":40}");
            JsonObject all = ok("manage_waypoints", "{}");
            expect(all.toString(), all.get("found").getAsInt() == 2 && all.getAsJsonArray("waypoints").get(0).toString().contains("家 Home"));
            expect("query", ok("manage_waypoints", "{\"query\":\"PORTAL\"}").get("found").getAsInt() == 1);
            JsonObject moved = ok("manage_waypoints", "{\"action\":\"save\",\"name\":\"nether Portal\",\"x\":31,\"y\":-60,\"z\":40}");
            expect(moved.toString(), moved.getAsJsonObject("replaced").get("x").getAsInt() == 30);
            ok("manage_waypoints", "{\"action\":\"delete\",\"name\":\"nether portal\"}");
            expectError("manage_waypoints", "{\"action\":\"delete\",\"name\":\"nether portal\"}", "家 home");
            Path file = server.computeOnServer(s -> s.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)).resolve("agy-terminal/" + onServer(ServerPlayer::getStringUUID) + ".json");
            expect("kept in the world folder", Files.readString(file).contains("bed and chests"));
        });

        check("a bar shows what the AI does, and the stop key ends it", () -> {
            expect("bar before", statusBar() == null);
            var hold = mcp.start("move_player", "{\"sneak\":true,\"durationTicks\":160}");
            context.waitTicks(20);
            expect("bar: " + statusBar(), statusBar() != null && statusBar().contains("按键") && statusBar().contains("F8"));
            context.takeScreenshot("status-bar");
            stopKeyEnds(hold);
            context.waitTicks(2);
            expect("sneaks on", !onServer(p -> p.isShiftKeyDown()));

            for (boolean terminal : new boolean[]{false, true}) {
                hold = mcp.start("move_player", "{\"sneak\":true,\"durationTicks\":160}");
                context.waitTicks(20);
                context.runOnClient(client -> client.gui.setScreen(terminal ? new AgyTerminalScreen(AgyTerminalClient.getBuffer()) : new ChatScreen("", false)));
                context.waitTicks(5);
                stopKeyEnds(hold);
                expect("the screen closed", context.computeOnClient(client -> terminal ? client.gui.screen() instanceof AgyTerminalScreen : client.gui.screen() instanceof ChatScreen));
            }
            context.runOnClient(client -> client.gui.setScreen(null));

            ok("get_server_status", "{}");
            context.waitTicks(10);
            expect("thinking: " + statusBar(), statusBar() != null && statusBar().contains(UNIONCLEF ? "自动保护" : "正在操作"));
        });

        check("events are recorded, and pushed only when turned on", () -> {
            long before = ok("get_recent_events", "{}").get("lastSeq").getAsLong();
            CompletableFuture<Mcp.Result> waiting = mcp.start("get_recent_events", "{\"since\":" + before + ",\"types\":\"damaged\",\"waitSeconds\":20}");
            context.waitTicks(5);
            command("damage " + me + " 3 minecraft:generic");
            Mcp.Result news = mcp.await(waiting);
            expect(news.text(), news.text().contains("damaged") && news.text().contains("\"terminalPush\":false"));
            context.runOnClient(client -> {
                client.player.connection.sendChat("help");
                client.player.connection.sendChat("@agy come here");
            });
            JsonObject words = ok("get_recent_events", "{\"since\":" + before + ",\"types\":\"owner_message\",\"waitSeconds\":5}");
            expect(words.toString(), words.toString().contains("come here"));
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

            if (UNIONCLEF) {
                ok("walk_to", "{\"x\":6.5,\"z\":0.5}");
                expect("walked", distanceTo(6.5, GROUND, 0.5) < 2);
                expectTerminal("after walking");
                command("setblock 9 -60 0 stone");
                give("wooden_pickaxe", 1);
                ok("mine_block", "{\"x\":9,\"y\":-60,\"z\":0}");
                expectBlock(9, GROUND, 0, "air");
                expectTerminal("after mining");
                give("oak_log", 4);
                ok("unionclef_command", "{\"command\":\"@get stone_axe\",\"waitSeconds\":1}");
                ok("unionclef_command", "{\"command\":\"@get wooden_axe\"}");
                expect("axes " + count("wooden_axe"), count("wooden_axe") == 1);
                waitUntil("the terminal is back after crafting", () -> terminalOpen(), 20);
                give("iron_sword", 1);
                zombie(6, 6);
                waitUntil("kills the zombie behind the terminal", () -> mobs("zombie") == 0, 400);
                expect("health " + health(), health() > 10);
                expectTerminal("after a fight");
                onServer(p -> {
                    p.setHealth(20);
                    return null;
                });
            }
            eatByHand();
            expectTerminal("after eating");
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
                client.gui.screen().onClose();
                client.player.connection.sendCommand("agy stop");
            });
            command("deop " + me);
        });

        check("use_item holds the button until the food is eaten", this::eatByHand);

        check("run_command returns what the game says, to the console and to the player", () -> {
            expect("console", ok("run_command", "{\"command\":\"difficulty\"}").getAsJsonArray("output").size() == 1);
            expect("direct", ok("run_command", "{\"command\":\"tellraw @s \\\"psst\\\"\",\"asPlayer\":\"" + me + "\"}").toString().contains("[\"psst\"]"));
            expectError("run_command", "{\"command\":\"setblock 0 0\"}", "setblock 0 0");
            ok("give_item", "{\"item\":\"minecraft:torch\",\"count\":3}");
            expect("torches", count("torch") == 3);
            ok("set_block", "{\"x\":3,\"y\":-60,\"z\":0,\"block\":\"oak_stairs[facing=north]\"}");
            expectBlock(3, GROUND, 0, "oak_stairs");
        });

        if (WORLDEDIT) worldEdit();
        if (!UNIONCLEF) withoutUnionClef();
        else {
            moving();
            working();
            safety();
            command("gamerule natural_health_regeneration true");
            guard();
            interruptions();
            command("gamerule natural_health_regeneration false");
        }
    }

    /** Presses the stop key while a tool works. */
    private void stopKeyEnds(CompletableFuture<Mcp.Result> work) {
        expect("it is over already", !work.isDone());
        context.getInput().pressKey(InputConstants.KEY_F8);
        context.waitTicks(3);
        expect("the bar stays: " + statusBar(), statusBar() == null);
        Mcp.Result result = mcp.await(work);
        expect(result.text(), result.text().contains("cancelled") && result.text().contains("player_stop"));
        expect("guard", !context.computeOnClient(client -> com.agy.mc.client.ClientAgent.isSteering()));
    }

    /** The text of the boss bar of this mod, or null. */
    private String statusBar() {
        return context.computeOnClient(client -> {
            try {
                var overlay = client.gui.hud.getBossOverlay();
                var events = overlay.getClass().getDeclaredField("events");
                events.setAccessible(true);
                for (Object bar : ((java.util.Map<?, ?>) events.get(overlay)).values()) return ((net.minecraft.world.BossEvent) bar).getName().getString();
                return null;
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        });
    }

    private static java.awt.image.BufferedImage picture(Mcp.Result shot, String file) throws IOException {
        expect(shot.text(), !shot.isError() && shot.imageBase64() != null);
        byte[] jpeg = Base64.getDecoder().decode(shot.imageBase64());
        Files.write(Path.of(file), jpeg);
        return javax.imageio.ImageIO.read(new ByteArrayInputStream(jpeg));
    }

    private void withoutUnionClef() {
        check("what needs UnionClef says how to get it", () -> {
            for (String call : List.of("walk_to {\"x\":8.5,\"z\":0.5}", "unionclef_command {\"command\":\"@get oak_log\"}", "unionclef_status {}")) {
                String[] parts = call.split(" ", 2);
                expectError(parts[0], parts[1], "unionclef-1.0.1+26.2.jar");
            }
            command("setblock 6 -60 0 stone");
            expectError("mine_block", "{\"x\":6,\"y\":-60,\"z\":0}", "UnionClef");
            command("summon pig 5 -60 5");
            expectError("attack_entity", "{\"entityType\":\"pig\"}", "UnionClef");
            ok("stop_player_control", "{}");
        });
    }

    private void worldEdit() {
        check("WorldEdit answers come back, and its undo brings chests back with their contents", () -> {
            command("op " + me);
            command("setblock 6 -60 6 chest");
            command("item replace block 6 -60 6 container.4 with diamond 5");
            ok("run_command", "{\"command\":\"//pos1 5,-60,5\"}");
            ok("run_command", "{\"command\":\"//pos2 7,-58,7\"}");
            JsonObject set = ok("run_command", "{\"command\":\"//set stone\"}");
            expect(set.toString(), set.getAsJsonArray("output").toString().contains("27"));
            expectBlock(6, GROUND, 6, "stone");
            expectError("run_command", "{\"command\":\"//set nosuchblock\"}", "nosuchblock");
            JsonObject undo = ok("run_command", "{\"command\":\"//undo\"}");
            expect(undo.toString(), !undo.getAsJsonArray("output").isEmpty());
            expectBlock(6, GROUND, 6, "chest");
            command("tp " + me + " 4.5 -60 4.5"); // walking there needs UnionClef
            expect("contents", ok("manage_container", "{\"x\":6,\"y\":-60,\"z\":6}").toString().contains("\"minecraft:diamond\":5"));

            ok("run_command", "{\"command\":\"//limit 20\"}");
            expectError("run_command", "{\"command\":\"//set stone\"}", "Max blocks");
            ok("run_command", "{\"command\":\"//undo\"}");
            ok("run_command", "{\"command\":\"//limit\"}");
            command("deop " + me);
            mcp.call("run_command", "{\"command\":\"//set stone\"}");
            expectBlock(5, GROUND, 5, "air"); // the AI may not do more with WorldEdit than its player
        });

        check("a schematic is saved, listed, loaded, turned and pasted where the playbook says", () -> {
            command("op " + me);
            command("fill 5 -60 7 8 -59 7 gold_block");
            command("setblock 5 -58 7 diamond_block");
            for (String line : List.of("//pos1 5,-60,7", "//pos2 8,-58,7", "//copy", "//schem save -f agytest")) ok("run_command", "{\"command\":\"" + line + "\"}");
            JsonObject list = ok("list_schematics", "{\"query\":\"AGYTEST\"}");
            expect(list.toString(), list.get("worldEdit").getAsBoolean() && list.toString().contains("\"sizeX\":4,\"sizeY\":3,\"sizeZ\":1"));
            ok("run_command", "{\"command\":\"/clearclipboard\"}");
            JsonObject load = ok("run_command", "{\"command\":\"//schem load agytest.schem\"}");
            expect("waits for the answer: " + load, load.toString().contains("loaded"));
            ok("run_command", "{\"command\":\"//rotate 90\"}");
            ok("run_command", "{\"command\":\"//paste -n\"}");
            JsonObject size = ok("run_command", "{\"command\":\"//size\"}");
            expect(size.toString(), size.toString().contains("(-7, -60, 5)") && size.toString().contains("(-7, -58, 8)"));
            expectBlock(-7, GROUND, 5, "air");
            ok("run_command", "{\"command\":\"//paste -a\"}");
            for (int z = 5; z <= 8; z++) expectBlock(-7, GROUND, z, "gold_block");
            expectBlock(-7, GROUND + 2, 5, "diamond_block");
            expectError("run_command", "{\"command\":\"//schem load nosuchfile\"}", "schematic filename");
            ok("run_command", "{\"command\":\"//schem delete agytest.schem\"}");
            command("deop " + me);
        });
    }

    private void moving() {
        check("walk_to goes around a wall", () -> {
            command("fill 4 -60 -4 4 -58 4 stone");
            JsonObject out = ok("walk_to", "{\"x\":8.5,\"z\":0.5}");
            expect(out.toString(), distanceTo(8.5, GROUND, 0.5) < 2 && out.get("arrived").getAsBoolean());
            expectBlock(4, GROUND, 0, "stone");
        });

        check("walk_to climbs a ladder and opens a door", () -> {
            command("fill 6 -60 -1 9 -56 2 stone");
            command("fill 5 -60 0 5 -56 0 ladder[facing=west]");
            JsonObject up = ok("walk_to", "{\"x\":7.5,\"y\":-55,\"z\":0.5,\"maxSeconds\":30}");
            expect("up: " + up, distanceTo(7.5, -55, 0.5) < 2);

            reset();
            command("fill 4 -60 -20 4 -58 20 stone");
            command("setblock 4 -60 0 oak_door[half=lower,facing=east]");
            command("setblock 4 -59 0 oak_door[half=upper,facing=east]");
            JsonObject through = ok("walk_to", "{\"x\":8.5,\"z\":0.5,\"maxSeconds\":30}");
            expect("door: " + through, distanceTo(8.5, GROUND, 0.5) < 2);
        });

        check("walk_to says so when there is no way, and leaves the walls alone, where @goto digs", () -> {
            give("diamond_pickaxe", 1);
            command("fill 6 -61 -3 12 -57 3 stone hollow");
            JsonObject out = ok("walk_to", "{\"x\":9.5,\"y\":-60,\"z\":0.5,\"maxSeconds\":25}");
            expect(out.toString(), distanceTo(9.5, GROUND, 0.5) > 2 && !out.get("arrived").getAsBoolean());
            for (int z = -3; z <= 3; z++) for (int y = -60; y <= -58; y++) expectBlock(6, y, z, "stone");
            JsonObject dug = ok("unionclef_command", "{\"command\":\"@goto 9 -60 0\"}");
            expect(dug.toString(), distanceTo(9.5, GROUND, 0.5) < 2 && dug.get("reason").getAsString().equals("finished"));
        });

        check("a running walk stops on stop_player_control", () -> {
            ok("walk_to", "{\"x\":60.5,\"z\":0.5,\"waitForArrival\":false}");
            context.waitTicks(30);
            ok("stop_player_control", "{}");
            context.waitTicks(10);
            Vec3 stopped = onServer(ServerPlayer::position);
            context.waitTicks(20);
            expect("moved before the stop: " + stopped, stopped.x > 2 && stopped.x < 50);
            expect("still moving", onServer(ServerPlayer::position).distanceTo(stopped) < 0.1);
            expect("UnionClef is still busy", !UnionClefState.isActive());
        });

        check("the stop key ends a job of UnionClef and the protection", () -> {
            var job = mcp.start("unionclef_command", "{\"command\":\"@goto 60 0\"}");
            context.waitTicks(60);
            expect("bar: " + statusBar(), statusBar() != null && statusBar().contains("@goto 60 0"));
            context.takeScreenshot("status-bar-job");
            stopKeyEnds(job);
            context.waitTicks(20);
            Vec3 stopped = onServer(ServerPlayer::position);
            context.waitTicks(40);
            expect("walks on", stopped.x > 2 && onServer(ServerPlayer::position).distanceTo(stopped) < 0.1);
            expect("UnionClef is still busy", !UnionClefState.isActive());
        });
    }

    private void working() {
        check("mine_block walks up, takes the right tool and breaks only that block", () -> {
            command("item replace entity " + me + " hotbar.0 with stick");
            command("item replace entity " + me + " inventory.3 with iron_pickaxe");
            command("fill 10 -60 0 10 -59 1 iron_ore");
            JsonObject out = ok("mine_block", "{\"x\":10,\"y\":-60,\"z\":0}");
            expect(out.toString(), out.get("destroyed").getAsBoolean());
            expectBlock(10, GROUND, 0, "air");
            expectBlock(10, GROUND, 1, "iron_ore");
            expectBlock(10, GROUND + 1, 0, "iron_ore");

            context.runOnClient(client -> client.gui.setScreen(new PauseScreen(true))); // as after switching to another window
            ok("mine_block", "{\"x\":10,\"y\":-60,\"z\":1}");
            context.runOnClient(client -> client.gui.setScreen(null));
            expectBlock(10, GROUND, 1, "air");
        });

        check("jobs gather, craft and smelt, and say what came of it", () -> {
            give("iron_axe", 1);
            command("fill 6 -60 2 6 -58 2 oak_log");
            command("fill 9 -60 -3 9 -59 -3 oak_log");
            JsonObject logs = ok("unionclef_command", "{\"command\":\"@get oak_log 4\"}");
            expect(logs.toString(), logs.getAsJsonObject("gained").get("minecraft:oak_log").getAsInt() >= 4);
            JsonObject pickaxe = ok("unionclef_command", "{\"command\":\"get wooden_pickaxe\"}");
            expect(pickaxe.toString(), count("wooden_pickaxe") == 1);
            expectError("unionclef_command", "{\"command\":\"@get nosuchthing\"}", "nosuchthing");
            expectError("unionclef_command", "{\"command\":\"@dance\"}", "dance");
        });

        check("a job smelts iron", () -> {
            give("furnace", 1);
            give("raw_iron", 2);
            give("coal", 2);
            give("iron_pickaxe", 1);
            JsonObject out = ok("unionclef_command", "{\"command\":\"@get iron_ingot 2\"}");
            expect(out.toString(), count("iron_ingot") == 2);
        });

        check("a long job goes on after the answer, reports progress, and its end is an event", () -> {
            long before = ok("get_recent_events", "{}").get("lastSeq").getAsLong();
            JsonObject out = ok("unionclef_command", "{\"command\":\"@goto 40 0\",\"waitSeconds\":1}");
            expect(out.toString(), out.get("status").getAsString().equals("running") && out.has("unionclef"));
            JsonObject status = ok("unionclef_status", "{}");
            expect(status.toString(), !status.getAsJsonObject("unionclef").getAsJsonArray("tasks").isEmpty());
            JsonObject end = ok("get_recent_events", "{\"since\":" + before + ",\"types\":\"task\",\"waitSeconds\":40}");
            expect(end.toString(), end.toString().contains("@goto 40 0") && end.toString().contains("finished"));
        });

        check("hunger does not make it leave a job to look for food", () -> {
            onServer(p -> {
                p.getFoodData().setFoodLevel(3);
                return null;
            });
            command("summon cow -8 -60 0");
            JsonObject out = ok("unionclef_command", "{\"command\":\"@goto 20 0\"}");
            expect(out.toString(), distanceTo(20.5, GROUND, 0.5) < 2 && mobs("cow") == 1);
        });

        check("attack_entity fights the one it was told to", () -> {
            give("iron_sword", 1);
            command("summon pig 8 -60 3");
            command("summon cow 6 -60 -3");
            JsonObject out = ok("attack_entity", "{\"entityType\":\"pig\"}");
            expect(out.toString(), out.get("defeated").getAsBoolean() && mobs("pig") == 0 && mobs("cow") == 1);
            expectError("attack_entity", "{\"entityType\":\"player\"}", "No matching");
        });
    }

    private void safety() {
        check("UnionClef's open doors stay shut, also after it reloads its settings", () -> {
            for (int round = 0; round < 2; round++) {
                expect(UnionClefState.unsafe(), UnionClefState.unsafe().isEmpty());
                for (int port : new int[]{25333, 25334, UnionClefState.mcpPort()}) expect("something listens on " + port, !isOpen(port));
                ok("unionclef_command", "{\"command\":\"@reload_settings\"}");
                context.waitTicks(40);
            }
        });
    }

    /** The AI is thinking: no tool runs, but the player must live. */
    private void guard() {
        check("guard: a zombie from behind", () -> {
            command("item replace entity " + me + " inventory.5 with iron_sword");
            command("tp " + me + " 0.5 -60 0.5 180 0");
            ok("get_server_status", "{}");
            zombie(0, 6);
            waitUntil("kills the zombie", () -> mobs("zombie") == 0, 400);
            expect("health " + health(), health() > 10);
            context.waitTicks(20);
            Vec3 after = onServer(ServerPlayer::position);
            context.waitTicks(40);
            expect("runs on after the fight", onServer(ServerPlayer::position).distanceTo(after) < 1);
        });

        check("guard: three zombies", () -> {
            give("stone_sword", 1);
            give("bread", 5);
            ok("get_server_status", "{}");
            for (int x : new int[]{-6, 0, 6}) zombie(x, 8);
            waitUntil("kills the zombies", () -> {
                expect("died", onServer(ServerPlayer::isAlive));
                return mobs("zombie") == 0;
            }, 1200);
        });

        check("guard: an archer", () -> {
            give("iron_sword", 1);
            ok("get_server_status", "{}");
            command("summon skeleton 0 -60 12 {equipment:{mainhand:{id:\"minecraft:bow\"},head:{id:\"minecraft:iron_helmet\"}}}");
            waitUntil("kills the skeleton", () -> mobs("skeleton") == 0, 800);
            expect("health " + health(), health() > 4);
        });

        check("guard: a creeper", () -> {
            give("iron_sword", 1);
            ok("get_server_status", "{}");
            command("summon creeper 0 -60 7");
            for (int i = 0; i < 60; i++) { // UnionClef may also just keep away from it
                watch();
                context.waitTicks(5);
                expect("health " + health(), health() > 6);
            }
        });

        check("guard: weak, unarmed and hungry", () -> {
            give("cooked_beef", 8);
            ok("get_server_status", "{}");
            onServer(p -> {
                p.setHealth(6);
                p.getFoodData().setFoodLevel(12);
                return null;
            });
            zombie(0, 3);
            for (int i = 0; i < 60; i++) {
                watch();
                context.waitTicks(5);
                expect("died", onServer(ServerPlayer::isAlive));
            }
            expect("did not eat", count("cooked_beef") < 8);
        });

        check("guard: lava", () -> {
            ok("get_server_status", "{}");
            command("effect give " + me + " fire_resistance 60 0 true");
            command("fill -1 -61 -1 1 -61 1 lava");
            command("tp " + me + " 0.5 -61 0.5");
            waitUntil("leaves the lava", () -> !onServer(p -> p.isInLava()), 200);
        });

        check("guard: ends by itself, on a stop, and when the player takes the keys", () -> {
            ok("get_server_status", "{}");
            context.waitTicks(20);
            expect("does not stand by", UnionClefState.isActive());
            context.waitTicks(610);
            expect("still stands by after 30 seconds", !UnionClefState.isActive());

            ok("get_server_status", "{}");
            context.waitTicks(20);
            ok("stop_player_control", "{}");
            context.waitTicks(20);
            expect("stands by after a stop", !UnionClefState.isActive());

            ok("get_server_status", "{}");
            context.waitTicks(20);
            context.getInput().holdKeyFor(options -> options.keyUp, 15);
            context.waitTicks(5);
            expect("steers against the player", !UnionClefState.isActive());
        });
    }

    private void interruptions() {
        check("an attack ends a walk at once, and the answer says who it was", () -> {
            JsonObject walk = attackedDuring("walk_to", "{\"x\":0.5,\"z\":60.5,\"maxSeconds\":40}", 2);
            JsonObject attacker = walk.getAsJsonObject("attacker");
            expect(walk.toString(), walk.get("interrupted").getAsString().equals("under_attack") && !walk.get("arrived").getAsBoolean()
                    && attacker.get("type").getAsString().equals("minecraft:zombie") && attacker.has("x"));
            JsonObject urgent = walk.getAsJsonObject("urgentAlerts");
            expect(urgent.toString(), urgent.get("food").getAsInt() == 20 && urgent.toString().contains("damaged"));
        });

        check("an attack during a job is told at once, but the job goes on", () -> {
            context.waitTicks(300); // for the last attack to be old news
            JsonObject job = attackedDuring("unionclef_command", "{\"command\":\"@goto 0 60\"}", 2);
            expect(job.toString(), job.get("interrupted").getAsString().equals("under_attack") && job.get("status").getAsString().equals("running"));
            waitUntil("arrives anyway", () -> distanceTo(0.5, GROUND, 60.5) < 3, 700);
        });

        check("danger between two calls comes with the next answer, once", () -> {
            ok("get_server_status", "{}");
            attack(3);
            context.waitTicks(25);
            JsonObject next = ok("get_server_status", "{}");
            expect(next.toString(), next.getAsJsonObject("urgentAlerts").toString().contains("minecraft:zombie") && !next.has("interrupted"));
            JsonObject after = ok("get_server_status", "{}");
            expect(after.toString(), !after.has("urgentAlerts") || !after.getAsJsonObject("urgentAlerts").toString().contains("damaged"));
        });
    }

    private void eatByHand() {
        command("clear " + me);
        give("bread", 3);
        ok("select_hotbar_slot", "{\"item\":\"bread\"}");
        onServer(p -> {
            p.getFoodData().setFoodLevel(16); // not hungry enough for UnionClef to eat by itself
            p.getFoodData().setSaturation(0);
            return null;
        });
        JsonObject out = ok("use_item", "{\"holdTicks\":40}");
        expect(out.toString(), count("bread") == 2);
    }

    private boolean terminalOpen() {
        return context.computeOnClient(client -> client.gui.screen() instanceof AgyTerminalScreen);
    }

    private void expectTerminal(String when) {
        expect("the terminal closed " + when, terminalOpen());
    }

    private static boolean isOpen(int port) {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private float health() {
        return onServer(ServerPlayer::getHealth);
    }

    private void zombie(int x, int z) {
        command("summon zombie " + x + " -60 " + z + " {equipment:{head:{id:\"minecraft:iron_helmet\"}}}");
    }

    /** Hurts the player in the name of a zombie that stands still far away. */
    private void attack(int damage) {
        command("kill @e[type=zombie]");
        command("execute at " + me + " run summon zombie ~14 ~ ~ {NoAI:1b,Tags:[\"far\"]}");
        command("damage " + me + " " + damage + " minecraft:mob_attack by @e[type=zombie,tag=far,limit=1]");
    }

    /** What a tool answers if this happens while it works. */
    private JsonObject attackedDuring(String tool, String args, int damage) {
        CompletableFuture<Mcp.Result> work = mcp.start(tool, args);
        context.waitTicks(40);
        expect(tool + " is over already", !work.isDone());
        long start = System.currentTimeMillis();
        attack(damage);
        JsonObject out = mcp.await(work).json();
        long millis = System.currentTimeMillis() - start;
        expect(tool + " answered only after " + millis + " ms", millis < 5000);
        return out;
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
        context.runOnClient(client -> {
            if (client.gui.screen() != null) client.gui.screen().onClose();
        });
        mcp.call("stop_player_control", "{}");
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
