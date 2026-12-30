package com.agy.mc.client.control;

import com.agy.mc.game.ItemChoice;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** Digs one block with the best tool, for as long as it takes. */
public final class DigTask implements ClientTask {
    private final BlockPos pos;
    private Block block;

    public DigTask(BlockPos pos) {
        this.pos = pos;
    }

    @Override
    public JsonObject tick(Minecraft client, LocalPlayer player, MoveKeys keys) {
        BlockState state = client.level.getBlockState(pos);
        if (block == null) block = state.getBlock();
        if (state.isAir() || state.getBlock() != block) return end("done", true);
        if (!player.isWithinBlockInteractionRange(pos, 0)) return end("out_of_reach", false);
        Hotbar.select(client, player, ItemChoice.toolFor(player.getInventory(), state));
        if (state.getDestroyProgress(player, client.level, pos) <= 0) return end("unbreakable", false);

        Vec3 center = Vec3.atCenterOf(pos);
        Steering.lookAt(player, center);
        Vec3 toEye = player.getEyePosition().subtract(center);
        if (client.gameMode.continueDestroyBlock(pos, Direction.getApproximateNearest(toEye.x, toEye.y, toEye.z))) {
            player.swing(InteractionHand.MAIN_HAND);
        }
        return client.level.getBlockState(pos).getBlock() != block ? end("done", true) : null;
    }

    @Override
    public void close(Minecraft client) {
        if (client.gameMode != null) client.gameMode.stopDestroyBlock();
    }

    private static JsonObject end(String reason, boolean broken) {
        JsonObject out = ClientTask.end(reason);
        out.addProperty("broken", broken);
        return out;
    }
}
