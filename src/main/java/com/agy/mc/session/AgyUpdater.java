package com.agy.mc.session;

import com.agy.mc.AgyTerminalMod;
import com.agy.mc.config.AgyConfig;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;

/**
 * Checks for and applies `agy` CLI updates in the background (local mode) or on demand
 * via `/agy update` (both local and bridge mode).
 *
 * Automatic runs never interrupt active PTY sessions: if a scheduled check fires while
 * sessions are open, it defers until the last session closes.
 */
public class AgyUpdater {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration VERSION_TIMEOUT = Duration.ofSeconds(10);

    public record UpdateResult(
            boolean ok,
            boolean updated,
            boolean skipped,
            String beforeVersion,
            String afterVersion,
            String message
    ) {
        public static UpdateResult skipped(String message) {
            return new UpdateResult(true, false, true, "", "", message);
        }

        public static UpdateResult fail(String beforeVersion, String message) {
            return new UpdateResult(false, false, false, nonNull(beforeVersion), "", message);
        }

        public static UpdateResult success(boolean updated, String beforeVersion, String afterVersion, String message) {
            return new UpdateResult(true, updated, false, nonNull(beforeVersion), nonNull(afterVersion), message);
        }

        private static String nonNull(String s) {
            return s == null ? "" : s;
        }
    }

    private final AgyConfig config;
    private final IntSupplier activeSessions;
    private final Duration updateTimeout;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean pendingAutoUpdate = new AtomicBoolean(false);
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private volatile ScheduledExecutorService scheduler;
    private volatile UpdateResult lastResult;

    public AgyUpdater(AgyConfig config, IntSupplier activeSessions) {
        this(config, activeSessions, DEFAULT_TIMEOUT);
    }

    AgyUpdater(AgyConfig config, IntSupplier activeSessions, Duration updateTimeout) {
        this.config = config;
        this.activeSessions = activeSessions;
        this.updateTimeout = updateTimeout;
    }

    /** Starts background auto-update scheduling for local mode. Bridge mode schedules its own checks. */
    public void start() {
        if (stopped.get() || !config.autoUpdateAgy || "bridge".equalsIgnoreCase(config.agyMode)) {
            return;
        }
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agy-cli-updater");
            t.setDaemon(true);
            return t;
        });
        this.scheduler = exec;

        long intervalHours = config.autoUpdateIntervalHours;
        if (intervalHours > 0) {
            exec.scheduleWithFixedDelay(this::runAutoCheck, 0, intervalHours, TimeUnit.HOURS);
        } else {
            exec.execute(this::runAutoCheck);
        }
    }

    public void stop() {
        stopped.set(true);
        ScheduledExecutorService exec = this.scheduler;
        if (exec != null) {
            exec.shutdownNow();
            this.scheduler = null;
        }
    }

    /** Called when active PTY sessions drop to zero so a deferred automatic update can run. */
    public void onSessionsIdle() {
        if (stopped.get() || !config.autoUpdateAgy || "bridge".equalsIgnoreCase(config.agyMode)) {
            return;
        }
        if (!pendingAutoUpdate.get()) {
            return;
        }
        ScheduledExecutorService exec = this.scheduler;
        if (exec != null && !exec.isShutdown()) {
            exec.execute(this::runAutoCheck);
        } else {
            Thread.ofVirtual().name("agy-cli-updater-idle").start(this::runAutoCheck);
        }
    }

    public boolean isUpdating() {
        return running.get();
    }

    public UpdateResult getLastResult() {
        return lastResult;
    }

    /** Runs an automatic check, deferring if any PTY session is currently active. */
    public UpdateResult runAutoCheck() {
        if (stopped.get() || !config.autoUpdateAgy) {
            return UpdateResult.skipped("Auto-update is disabled.");
        }
        if (activeSessions.getAsInt() > 0) {
            pendingAutoUpdate.set(true);
            AgyTerminalMod.LOGGER.info("Deferred automatic agy CLI update while {} session(s) are active.", activeSessions.getAsInt());
            return UpdateResult.skipped("Deferred while sessions are active.");
        }
        if (!running.compareAndSet(false, true)) {
            return UpdateResult.skipped("An agy CLI update is already running.");
        }
        pendingAutoUpdate.set(false);
        try {
            UpdateResult result = executeLocalUpdate();
            lastResult = result;
            logResult(result, true);
            return result;
        } finally {
            running.set(false);
        }
    }

    /** Manually triggers an immediate update check (works in both local and bridge modes). */
    public UpdateResult updateNow() {
        if ("bridge".equalsIgnoreCase(config.agyMode)) {
            UpdateResult result = triggerBridgeUpdate();
            lastResult = result;
            logResult(result, false);
            return result;
        }
        if (!running.compareAndSet(false, true)) {
            return UpdateResult.skipped("agy CLI 更新正在进行中，请稍候。");
        }
        pendingAutoUpdate.set(false);
        try {
            UpdateResult result = executeLocalUpdate();
            lastResult = result;
            logResult(result, false);
            return result;
        } finally {
            running.set(false);
        }
    }

    private UpdateResult executeLocalUpdate() {
        String cmd = resolveExecutable(config.agyCommand);
        String before = readVersion(cmd);

        CommandOutput updateOut = runCommand(List.of(cmd, "update"), updateTimeout);
        if (updateOut.timedOut) {
            return UpdateResult.fail(before, "agy update timed out after " + updateTimeout.toSeconds() + "s");
        }
        if (updateOut.error != null) {
            return UpdateResult.fail(before, "Failed to run '" + cmd + " update': " + updateOut.error);
        }
        if (updateOut.exitCode != 0) {
            String detail = summarizeOutput(updateOut.output);
            String msg = "agy update exited with code " + updateOut.exitCode + (detail.isEmpty() ? "" : ": " + detail);
            return UpdateResult.fail(before, msg);
        }

        String after = readVersion(cmd);
        boolean updated = !before.isEmpty() && !after.isEmpty() && !before.equals(after);
        String msg;
        if (updated) {
            msg = "Updated agy CLI: " + before + " -> " + after;
        } else if (!after.isEmpty()) {
            msg = "agy CLI is up to date (" + after + ")";
        } else {
            String detail = summarizeOutput(updateOut.output);
            msg = detail.isEmpty() ? "agy update completed" : detail;
        }
        return UpdateResult.success(updated, before, after, msg);
    }

    private UpdateResult triggerBridgeUpdate() {
        int timeoutMs = (int) Math.min(Integer.MAX_VALUE, updateTimeout.toMillis() + 15_000L);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(config.bridgeHost, config.bridgePort), 5000);
            socket.setSoTimeout(timeoutMs);
            socket.setTcpNoDelay(true);

            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));

            JsonObject req = new JsonObject();
            req.addProperty("token", config.bridgeToken == null ? "" : config.bridgeToken);
            byte[] payload = GSON.toJson(req).getBytes(StandardCharsets.UTF_8);

            out.writeByte('U');
            out.writeInt(payload.length);
            out.write(payload);
            out.flush();

            byte frameType = in.readByte();
            int len = in.readInt();
            if (len < 0 || len > 1024 * 1024) {
                return UpdateResult.fail("", "Invalid response length from bridge: " + len);
            }
            byte[] respBytes = len > 0 ? in.readNBytes(len) : new byte[0];
            if (respBytes.length < len) {
                throw new EOFException("Truncated response from bridge");
            }
            String text = new String(respBytes, StandardCharsets.UTF_8);
            if (frameType == 'X') {
                return UpdateResult.fail("", text);
            }
            if (frameType != 'U') {
                return UpdateResult.fail("", "Unexpected bridge frame type: " + (char) frameType);
            }
            JsonObject obj = JsonParser.parseString(text).getAsJsonObject();
            boolean ok = obj.has("ok") && obj.get("ok").getAsBoolean();
            boolean updated = obj.has("updated") && obj.get("updated").getAsBoolean();
            boolean skipped = obj.has("skipped") && obj.get("skipped").getAsBoolean();
            String before = obj.has("before") && !obj.get("before").isJsonNull() ? obj.get("before").getAsString() : "";
            String after = obj.has("after") && !obj.get("after").isJsonNull() ? obj.get("after").getAsString() : "";
            String message = obj.has("message") && !obj.get("message").isJsonNull() ? obj.get("message").getAsString() : "";
            return new UpdateResult(ok, updated, skipped, before, after, message);
        } catch (Exception e) {
            return UpdateResult.fail("", "Bridge update request failed (" + config.bridgeHost + ":" + config.bridgePort + "): " + e.getMessage());
        }
    }

    private String readVersion(String cmd) {
        CommandOutput out = runCommand(List.of(cmd, "--version"), VERSION_TIMEOUT);
        if (out.timedOut || out.error != null || out.exitCode != 0) {
            return "";
        }
        return firstNonEmptyLine(out.output);
    }

    private static String resolveExecutable(String raw) {
        String cmd = (raw == null || raw.isBlank()) ? "agy" : raw.trim();
        if (cmd.equals("~") || cmd.startsWith("~/")) {
            return System.getProperty("user.home") + cmd.substring(1);
        }
        return cmd;
    }

    private record CommandOutput(int exitCode, String output, boolean timedOut, String error) {}

    private static CommandOutput runCommand(List<String> command, Duration timeout) {
        Process process = null;
        try {
            Path first = Path.of(command.getFirst());
            if ((command.getFirst().contains("/") || command.getFirst().contains("\\")) && !Files.exists(first)) {
                return new CommandOutput(-1, "", false, "Executable not found: " + command.getFirst());
            }
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            process = pb.start();
            process.getOutputStream().close();

            StringBuilder sb = new StringBuilder();
            Process procRef = process;
            Thread reader = Thread.ofVirtual().name("agy-updater-io").start(() -> {
                try (var in = procRef.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (sb.length() < 16_384) {
                            sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                        }
                    }
                } catch (IOException ignored) {
                }
            });

            boolean finished = process.waitFor(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
            if (!finished) {
                destroyTree(process);
                reader.join(2000);
                return new CommandOutput(-1, sb.toString(), true, null);
            }
            reader.join(2000);
            return new CommandOutput(process.exitValue(), sb.toString(), false, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                destroyTree(process);
            }
            return new CommandOutput(-1, "", false, "Interrupted");
        } catch (IOException e) {
            return new CommandOutput(-1, "", false, e.getMessage());
        }
    }

    private static void destroyTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
        }
        process.destroyForcibly();
    }

    private static String firstNonEmptyLine(String text) {
        if (text == null) return "";
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        return "";
    }

    private static String summarizeOutput(String text) {
        String line = firstNonEmptyLine(text);
        if (line.length() > 240) {
            return line.substring(0, 240) + "...";
        }
        return line;
    }

    private static void logResult(UpdateResult result, boolean automatic) {
        String prefix = automatic ? "[auto-update]" : "[update]";
        if (!result.ok()) {
            AgyTerminalMod.LOGGER.warn("{} agy CLI update failed: {}", prefix, result.message());
        } else if (result.updated()) {
            AgyTerminalMod.LOGGER.info("{} {}", prefix, result.message());
        } else if (!result.skipped()) {
            AgyTerminalMod.LOGGER.info("{} {}", prefix, result.message());
        }
    }
}
