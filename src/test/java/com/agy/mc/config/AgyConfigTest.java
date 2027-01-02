package com.agy.mc.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class AgyConfigTest {
    @TempDir
    Path dir;

    @Test
    void neverOverwritesABrokenConfig() throws IOException {
        Path file = dir.resolve("agy-terminal.json");
        for (String broken : new String[]{"{\"bridgeToken\": \"keep-me\", \"projects\": {\"a\": \"/b\",}", ""}) {
            Files.writeString(file, broken);
            assertNotNull(AgyConfig.load(file).loadError);
            assertEquals(broken, Files.readString(file));
        }
    }

    @Test
    void keepsTokensAndFillsInNewSettings() throws IOException {
        Path file = dir.resolve("agy-terminal.json");
        Files.writeString(file, "{\"bridgeToken\": \"b\", \"mcpAuthToken\": \"m\", \"agyMode\": \"bridge\"}");
        AgyConfig config = AgyConfig.load(file);
        assertNull(config.loadError);
        assertEquals("b", config.bridgeToken);
        assertEquals("m", config.mcpAuthToken);
        assertEquals(32, config.maxUnloadedChunks);
        assertTrue(config.autoUpdateAgy);
        assertEquals(6, config.autoUpdateIntervalHours);
    }

    @Test
    void createsAConfigWithTokensOnFirstStart() {
        Path file = dir.resolve("config/agy-terminal.json");
        String token = AgyConfig.load(file).bridgeToken;
        assertFalse(token.isBlank());
        assertEquals(token, AgyConfig.load(file).bridgeToken);
    }
}
