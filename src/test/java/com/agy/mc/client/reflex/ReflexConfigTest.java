package com.agy.mc.client.reflex;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReflexConfigTest {

    @Test
    void reflexesLeaveManualPlayAloneByDefault() {
        assertFalse(ReflexConfig.DEFAULT.isOn(false));
        assertTrue(ReflexConfig.DEFAULT.isOn(true));
        assertTrue(change("{\"mode\":\"always\"}").isOn(false));
        assertFalse(change("{\"mode\":\"off\"}").isOn(true));
    }

    @Test
    void changesOnlyWhatIsGiven() {
        assertEquals(new ReflexConfig("auto", false, true, true, true), change("{\"autoEat\":false,\"mode\":null}"));
        assertThrows(IllegalArgumentException.class, () -> change("{\"mode\":\"berserk\"}"));
    }

    private static ReflexConfig change(String json) {
        return ReflexConfig.DEFAULT.with(JsonParser.parseString(json).getAsJsonObject());
    }
}
