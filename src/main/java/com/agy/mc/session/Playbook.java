package com.agy.mc.session;

import com.agy.mc.AgyTerminalMod;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Puts the playbook into a player's workspace, for local mode. The bridge does the same in write_playbook. */
final class Playbook {
    private Playbook() {}

    /** The first line carries a hash of the rest, so that a newer playbook replaces an untouched one but never what somebody wrote. */
    static void seed(Path workspace) throws IOException {
        String text;
        try (InputStream in = AgyTerminalMod.class.getResourceAsStream("/minecraft-playbook.md")) {
            text = normalize(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        Path target = workspace.resolve("AGENTS.md");
        if (Files.exists(target)) {
            String[] now = normalize(Files.readString(target)).split("\n", 2);
            if (!now[0].startsWith(marker(now.length > 1 ? now[1] : ""))) return;
        }
        Files.writeString(target, marker(text) + ": updated by itself until you edit it. Own rules can also go into GEMINI.md. -->\n" + text);
    }

    private static String normalize(String text) {
        return text.replace("\r\n", "\n");
    }

    private static String marker(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return "<!-- agy-playbook " + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
