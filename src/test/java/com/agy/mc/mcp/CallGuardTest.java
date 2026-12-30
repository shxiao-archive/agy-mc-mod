package com.agy.mc.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CallGuardTest {
    private final JsonObject news = JsonParser.parseString("{\"interrupted\":\"under_attack\",\"urgentAlerts\":{\"health\":9.5}}").getAsJsonObject();

    @Test
    void newsComesFirstAndTheResultStaysWhole() {
        ToolCallResult result = CallGuard.attach(news, ToolCallResult.image(JsonParser.parseString("{\"mined\":3}").getAsJsonObject(), new byte[]{1}));
        JsonObject out = JsonParser.parseString(result.text()).getAsJsonObject();
        assertEquals(List.of("interrupted", "urgentAlerts", "mined"), List.copyOf(out.keySet()));
        assertFalse(result.isError());
        assertEquals(1, result.jpeg().length);
    }

    @Test
    void newsIsAddedToPlainTextAndErrorsToo() {
        for (String text : List.of("No matching target within 16 blocks.", "[1,2]", "")) {
            ToolCallResult result = CallGuard.attach(news, ToolCallResult.error(text));
            assertTrue(result.isError());
            assertTrue(result.text().startsWith(text) && result.text().contains("\"interrupted\":\"under_attack\""), result.text());
        }
    }
}
