package com.agy.mc.mcp.tools;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CommandToolsTest {
    @Test
    void recognizesErrorsByTheirColor() {
        assertTrue(CommandTools.isRed(Component.literal("Make a region selection first.").withStyle(ChatFormatting.RED)));
        assertTrue(CommandTools.isRed(Component.literal("").append(Component.literal("nested").withStyle(ChatFormatting.RED))));
        assertFalse(CommandTools.isRed(Component.literal("Operation completed (8 blocks).").withStyle(ChatFormatting.LIGHT_PURPLE)));
        assertFalse(CommandTools.isRed(Component.literal("8 blocks of ").append(Component.literal("redstone").withStyle(ChatFormatting.RED))));
        assertFalse(CommandTools.isRed(Component.empty()));
    }

    @Test
    void waitsForTheAnswerBehindAPleaseWait() {
        assertTrue(CommandTools.isUnanswered(List.of()));
        assertTrue(CommandTools.isUnanswered(List.of("(Please wait... loading schematic.)")));
        assertFalse(CommandTools.isUnanswered(List.of("(Please wait... loading schematic.)", "house.schem loaded. Paste it with //paste")));
    }
}
