package com.agy.mc.mcp.tools;

import com.agy.mc.agent.AutoNotifier;
import com.agy.mc.agent.ClientLink;
import com.agy.mc.agent.EventFeed;
import com.agy.mc.agent.RunningCalls;
import com.agy.mc.agent.WorldMemory;
import com.agy.mc.config.AgyConfig;
import net.minecraft.server.MinecraftServer;

/** What the tools work with. */
public record ToolEnv(MinecraftServer server, AgyConfig config, ClientLink link, EventFeed events, AutoNotifier notifier, RunningCalls calls,
                      WorldMemory memory) {}
