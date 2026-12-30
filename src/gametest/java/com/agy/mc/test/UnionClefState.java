package com.agy.mc.test;

import adris.altoclef.AltoClef;
import adris.altoclef.butler.ButlerConfig;

/** Looks into UnionClef itself. Loaded only when that mod is there. */
final class UnionClefState {
    private UnionClefState() {}

    static boolean isActive() {
        return AltoClef.getInstance().getTaskRunner().isActive();
    }

    static String unsafe() {
        var settings = AltoClef.getInstance().getModSettings();
        return (ButlerConfig.getInstance().autoJoin ? "obeys chat " : "") + (settings.isMcpEnabled() ? "own MCP server " : "");
    }

    static int mcpPort() {
        return AltoClef.getInstance().getModSettings().getMcpPort();
    }
}
