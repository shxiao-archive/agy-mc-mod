package com.agy.mc.client;

/** Whether the AI is in the middle of its turn, also while it thinks between two tool calls. The server renews this with each call. */
final class AiLease {
    static final int TAKEOVER_TICKS = 10;
    static final int HUMAN_PAUSE_TICKS = 100;
    static final int AFTER_FIGHT_TICKS = 100;

    private int left;
    private int held;
    private int humanTicks;

    void set(int ticks) {
        left = ticks;
    }

    /** Never brings back a lease that was cleared in the meantime. */
    void shorten(int ticks) {
        left = Math.min(left, ticks);
    }

    void clear() {
        left = 0;
    }

    /**
     * @param humanActs the player themselves holds a key right now
     * @param defending UnionClef is fighting; the lease does not run out during a fight or right after it
     */
    void tick(boolean humanActs, boolean defending) {
        held = humanActs ? Math.min(TAKEOVER_TICKS, held + 1) : Math.max(0, held - 1);
        if (held == TAKEOVER_TICKS) {
            humanTicks = HUMAN_PAUSE_TICKS;
            left = 0;
        } else if (humanTicks > 0) {
            humanTicks--;
        }
        if (left > 0) left = defending ? Math.max(left - 1, AFTER_FIGHT_TICKS) : left - 1;
    }

    int left() {
        return left;
    }

    boolean isActive() {
        return left > 0 && !humanPlays();
    }

    /** The player took over a moment ago, so the AI must not steer unless it was told to do something new. */
    boolean humanPlays() {
        return humanTicks > 0;
    }
}
