package com.agy.mc.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

/** @param jpeg an image to show the model next to the text, or null */
public record ToolCallResult(String text, boolean isError, byte[] jpeg) {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    public static ToolCallResult ok(String text) {
        return new ToolCallResult(text, false, null);
    }

    public static ToolCallResult error(String text) {
        return new ToolCallResult(text, true, null);
    }

    public static ToolCallResult json(JsonObject out) {
        return ok(GSON.toJson(out));
    }

    /** A structured failure: the model still gets the details. */
    public static ToolCallResult errorJson(JsonObject out) {
        return error(GSON.toJson(out));
    }

    public static ToolCallResult image(JsonObject out, byte[] jpeg) {
        return new ToolCallResult(GSON.toJson(out), false, jpeg);
    }
}
