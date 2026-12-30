package com.agy.mc.client.unionclef;

import com.agy.mc.AgyTerminalMod;
import net.fabricmc.loader.api.FabricLoader;

/** Keeps UnionClef optional: only {@link UnionClef} touches its classes, and it loads only if the mod is there. */
public final class UnionClefLink {
    private static UnionClef unionClef;
    private static String missing = "not installed";
    private static boolean tried;

    private UnionClefLink() {}

    /** Null without UnionClef. Call on the client thread, once the game has started. */
    public static UnionClef get() {
        if (!tried) {
            tried = true;
            if (FabricLoader.getInstance().isModLoaded("altoclef")) {
                try {
                    unionClef = new UnionClef();
                    unionClef.secure();
                    AgyTerminalMod.LOGGER.info("UnionClef {} found and in use", version());
                } catch (RuntimeException | LinkageError e) {
                    unionClef = null;
                    missing = "UnionClef " + version() + " does not work with this agy-terminal";
                    AgyTerminalMod.LOGGER.error(missing, e);
                }
            }
        }
        return unionClef;
    }

    /** Whether it has a job or stands by to defend the player. */
    public static boolean isWorking() {
        return unionClef != null && unionClef.isWorking();
    }

    public static String missing() {
        return missing;
    }

    static String version() {
        return FabricLoader.getInstance().getModContainer("altoclef").map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse("none");
    }

    /**
     * Baritone's worker threads, which UnionClef brings along, keep the closed game running until Minecraft reports that as a
     * crash. So end the program ourselves, but only after the main thread is done, because by then every world is saved.
     */
    public static void exitAfter(Thread main) {
        if (!FabricLoader.getInstance().isModLoaded("baritone")) return;
        Thread.ofPlatform().daemon().name("agy-exit").start(() -> {
            try {
                main.join();
                Thread.sleep(3000); // Minecraft waits 10 s; Baritone writes its map cache in this time
            } catch (InterruptedException e) {
                return;
            }
            System.exit(0);
        });
    }
}
