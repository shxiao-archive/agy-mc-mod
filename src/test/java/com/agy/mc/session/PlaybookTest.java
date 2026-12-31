package com.agy.mc.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PlaybookTest {
    @TempDir
    Path workspace;

    /** What the player wrote stays; what nobody touched follows the version of the mod. */
    @Test
    void replacesOnlyAnUntouchedPlaybook() throws Exception {
        Path file = workspace.resolve("AGENTS.md");
        Playbook.seed(workspace);
        String fresh = Files.readString(file);
        assertTrue(fresh.contains("`unionclef_command`"), fresh);

        Files.writeString(file, "<!-- agy-playbook " + sha("an older playbook\n") + ": x -->\r\nan older playbook\r\n");
        Playbook.seed(workspace);
        assertEquals(fresh, Files.readString(file));

        for (String own : new String[]{fresh + "\n- Speak like a pirate.\n", "# My rules\n", ""}) {
            Files.writeString(file, own);
            Playbook.seed(workspace);
            assertEquals(own, Files.readString(file));
        }
    }

    private static String sha(String text) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
