package com.agy.mc.client.baritone;

import com.agy.mc.AgyTerminalMod;
import net.fabricmc.loader.api.FabricLoader;

/** Keeps Baritone optional: only {@link BaritoneMotor} touches its classes, and it loads only if the mod is there. */
public final class BaritoneLink {
    private static BaritoneMotor motor;
    private static boolean tried;

    private BaritoneLink() {}

    /** Null without Baritone. Call on the client thread, once the game has started. */
    public static BaritoneMotor get() {
        if (!tried) {
            tried = true;
            if (FabricLoader.getInstance().isModLoaded("baritone")) {
                try {
                    motor = new BaritoneMotor();
                    AgyTerminalMod.LOGGER.info("Baritone {} found and in use", version());
                } catch (RuntimeException | LinkageError e) {
                    AgyTerminalMod.LOGGER.error("Baritone {} does not work with this version; using the built-in movement", version(), e);
                }
            }
        }
        return motor;
    }

    /** The motor if something has used it already. */
    public static BaritoneMotor getIfUsed() {
        return motor;
    }

    public static String version() {
        return FabricLoader.getInstance().getModContainer("baritone").map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse("none");
    }

    /**
     * Baritone's worker threads keep the closed game running until Minecraft reports that as a crash. So end the program
     * ourselves, but only after the main thread is done, because by then every world is saved.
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
