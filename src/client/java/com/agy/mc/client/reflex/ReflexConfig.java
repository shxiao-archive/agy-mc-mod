package com.agy.mc.client.reflex;

import com.google.gson.JsonObject;

import java.util.Locale;
import java.util.Set;

/**
 * Which reflexes run and when. Kept in memory only and back to the defaults after leaving a server.
 *
 * @param mode auto: only while the AI moves the player; always: also during manual play; off
 */
public record ReflexConfig(String mode, boolean autoEat, boolean autoTool, boolean escapeHazards, boolean selfDefense) {
    public static final ReflexConfig DEFAULT = new ReflexConfig("auto", true, true, true, true);

    /** A copy with the values that are given. */
    public ReflexConfig with(JsonObject args) {
        String newMode = args.has("mode") && !args.get("mode").isJsonNull() ? args.get("mode").getAsString().trim().toLowerCase(Locale.ROOT) : mode;
        if (!Set.of("auto", "always", "off").contains(newMode)) {
            throw new IllegalArgumentException("Unknown reflex mode: " + newMode + " (use auto, always or off)");
        }
        return new ReflexConfig(newMode, flag(args, "autoEat", autoEat), flag(args, "autoTool", autoTool),
                flag(args, "escapeHazards", escapeHazards), flag(args, "selfDefense", selfDefense));
    }

    public boolean isOn(boolean aiInControl) {
        return mode.equals("always") || mode.equals("auto") && aiInControl;
    }

    public JsonObject toJson() {
        JsonObject out = new JsonObject();
        out.addProperty("mode", mode);
        out.addProperty("autoEat", autoEat);
        out.addProperty("autoTool", autoTool);
        out.addProperty("escapeHazards", escapeHazards);
        out.addProperty("selfDefense", selfDefense);
        return out;
    }

    private static boolean flag(JsonObject args, String key, boolean old) {
        return args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsBoolean() : old;
    }
}
