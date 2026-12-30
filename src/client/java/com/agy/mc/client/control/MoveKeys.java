package com.agy.mc.client.control;

import net.minecraft.client.Options;

/** The movement keys that something wants held during one tick. */
public final class MoveKeys {
    public boolean forward, back, left, right, jump, sneak, sprint;

    public boolean any() {
        return forward || back || left || right || jump || sneak || sprint;
    }

    public void apply(Options options) {
        options.keyUp.setDown(forward);
        options.keyDown.setDown(back);
        options.keyLeft.setDown(left);
        options.keyRight.setDown(right);
        options.keyJump.setDown(jump);
        options.keyShift.setDown(sneak);
        options.keySprint.setDown(sprint);
    }
}
