package com.agy.mc.session;

import com.agy.mc.config.AgyConfig;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AgyUpdaterTest {
    private static final boolean WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path dir;

    private Path createFakeAgy(Path versionFile, Path logFile, String nextVersion, int updateExitCode) throws IOException {
        if (WINDOWS) {
            Path script = dir.resolve("fake-agy.cmd");
            String body = "@echo off\r\n"
                    + "if \"%1\"==\"--version\" (\r\n"
                    + "  type \"" + versionFile.toAbsolutePath() + "\"\r\n"
                    + "  exit /b 0\r\n"
                    + ")\r\n"
                    + "if \"%1\"==\"update\" (\r\n"
                    + "  echo ran>>\"" + logFile.toAbsolutePath() + "\"\r\n"
                    + (updateExitCode == 0
                    ? "  echo " + nextVersion + ">\"" + versionFile.toAbsolutePath() + "\"\r\n"
                    : "  echo network unreachable\r\n")
                    + "  exit /b " + updateExitCode + "\r\n"
                    + ")\r\n"
                    + "exit /b 1\r\n";
            Files.writeString(script, body, StandardCharsets.UTF_8);
            return script;
        }
        Path script = dir.resolve("fake-agy.sh");
        String body = "#!/bin/sh\n"
                + "if [ \"$1\" = \"--version\" ]; then\n"
                + "  cat \"" + versionFile.toAbsolutePath() + "\"\n"
                + "  exit 0\n"
                + "fi\n"
                + "if [ \"$1\" = \"update\" ]; then\n"
                + "  echo ran >> \"" + logFile.toAbsolutePath() + "\"\n"
                + (updateExitCode == 0
                ? "  printf '%s\\n' \"" + nextVersion + "\" > \"" + versionFile.toAbsolutePath() + "\"\n"
                : "  echo network unreachable\n")
                + "  exit " + updateExitCode + "\n"
                + "fi\n"
                + "exit 1\n";
        Files.writeString(script, body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        return script;
    }

    @Test
    void localUpdateDetectsVersionBumpAndUpToDate() throws IOException {
        Path versionFile = dir.resolve("version.txt");
        Path logFile = dir.resolve("updates.log");
        Files.writeString(versionFile, "1.6.5\n");
        Path fakeAgy = createFakeAgy(versionFile, logFile, "1.6.7", 0);

        AgyConfig cfg = new AgyConfig();
        cfg.agyMode = "local";
        cfg.agyCommand = fakeAgy.toAbsolutePath().toString();

        AgyUpdater updater = new AgyUpdater(cfg, () -> 0, Duration.ofSeconds(15));
        AgyUpdater.UpdateResult first = updater.updateNow();
        assertTrue(first.ok(), first.message());
        assertTrue(first.updated());
        assertFalse(first.skipped());
        assertEquals("1.6.5", first.beforeVersion());
        assertEquals("1.6.7", first.afterVersion());

        AgyUpdater.UpdateResult second = updater.updateNow();
        assertTrue(second.ok(), second.message());
        assertFalse(second.updated());
        assertEquals("1.6.7", second.beforeVersion());
        assertEquals("1.6.7", second.afterVersion());
    }

    @Test
    void localUpdateReportsFailuresCleanly() throws IOException {
        Path versionFile = dir.resolve("version.txt");
        Path logFile = dir.resolve("updates.log");
        Files.writeString(versionFile, "1.6.5\n");
        Path fakeAgy = createFakeAgy(versionFile, logFile, "1.6.7", 2);

        AgyConfig cfg = new AgyConfig();
        cfg.agyMode = "local";
        cfg.agyCommand = fakeAgy.toAbsolutePath().toString();

        AgyUpdater updater = new AgyUpdater(cfg, () -> 0, Duration.ofSeconds(15));
        AgyUpdater.UpdateResult failed = updater.updateNow();
        assertFalse(failed.ok());
        assertFalse(failed.updated());
        assertTrue(failed.message().contains("code 2"), failed.message());
        assertTrue(failed.message().contains("network unreachable"), failed.message());

        cfg.agyCommand = dir.resolve("does-not-exist").toAbsolutePath().toString();
        AgyUpdater.UpdateResult missing = updater.updateNow();
        assertFalse(missing.ok());
    }

    @Test
    void autoUpdateDefersWhileSessionsActiveAndRunsWhenIdle() throws Exception {
        Path versionFile = dir.resolve("version.txt");
        Path logFile = dir.resolve("updates.log");
        Files.writeString(versionFile, "1.6.5\n");
        Path fakeAgy = createFakeAgy(versionFile, logFile, "1.6.7", 0);

        AgyConfig cfg = new AgyConfig();
        cfg.agyMode = "local";
        cfg.agyCommand = fakeAgy.toAbsolutePath().toString();
        cfg.autoUpdateAgy = true;

        AtomicInteger active = new AtomicInteger(1);
        AgyUpdater updater = new AgyUpdater(cfg, active::get, Duration.ofSeconds(15));
        try {
            AgyUpdater.UpdateResult deferred = updater.runAutoCheck();
            assertTrue(deferred.ok());
            assertTrue(deferred.skipped());
            assertFalse(Files.exists(logFile));

            active.set(0);
            updater.onSessionsIdle();

            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline && updater.getLastResult() == null) {
                Thread.sleep(50);
            }
            AgyUpdater.UpdateResult done = updater.getLastResult();
            assertNotNull(done, "Deferred auto-update should run once sessions become idle");
            assertTrue(done.ok(), done.message());
            assertTrue(done.updated());
            assertEquals("1.6.7", done.afterVersion());
        } finally {
            updater.stop();
        }
    }

    @Test
    void bridgeModeSendsUpdateFrameAndParsesReplies() throws Exception {
        AtomicReference<String> receivedToken = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            Thread mockBridge = Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 2; i++) {
                    try (Socket sock = server.accept()) {
                        DataInputStream in = new DataInputStream(sock.getInputStream());
                        DataOutputStream out = new DataOutputStream(sock.getOutputStream());
                        byte type = in.readByte();
                        int len = in.readInt();
                        JsonObject req = JsonParser.parseString(new String(in.readNBytes(len), StandardCharsets.UTF_8))
                                .getAsJsonObject();
                        receivedToken.set(req.get("token").getAsString());
                        assertEquals('U', type);

                        if ("secret".equals(req.get("token").getAsString())) {
                            byte[] resp = """
                                    {"ok":true,"updated":true,"skipped":false,"before":"1.6.5","after":"1.6.7","message":"Updated agy CLI: 1.6.5 -> 1.6.7"}
                                    """.trim().getBytes(StandardCharsets.UTF_8);
                            out.writeByte('U');
                            out.writeInt(resp.length);
                            out.write(resp);
                        } else {
                            byte[] err = "Authentication failed: bridgeToken mismatch".getBytes(StandardCharsets.UTF_8);
                            out.writeByte('X');
                            out.writeInt(err.length);
                            out.write(err);
                        }
                        out.flush();
                    } catch (IOException ignored) {
                    }
                }
            });

            AgyConfig cfg = new AgyConfig();
            cfg.agyMode = "bridge";
            cfg.bridgeHost = "127.0.0.1";
            cfg.bridgePort = server.getLocalPort();
            cfg.bridgeToken = "secret";

            AgyUpdater updater = new AgyUpdater(cfg, () -> 0, Duration.ofSeconds(10));
            AgyUpdater.UpdateResult ok = updater.updateNow();
            assertEquals("secret", receivedToken.get());
            assertTrue(ok.ok(), ok.message());
            assertTrue(ok.updated());
            assertEquals("1.6.5", ok.beforeVersion());
            assertEquals("1.6.7", ok.afterVersion());

            cfg.bridgeToken = "wrong";
            AgyUpdater.UpdateResult bad = updater.updateNow();
            assertFalse(bad.ok());
            assertTrue(bad.message().contains("bridgeToken mismatch"), bad.message());

            mockBridge.join(3000);
        }
    }
}
