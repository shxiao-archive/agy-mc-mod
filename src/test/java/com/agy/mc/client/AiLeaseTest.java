package com.agy.mc.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AiLeaseTest {
    private final AiLease lease = new AiLease();

    private void ticks(int n, boolean humanActs, boolean defending) {
        for (int i = 0; i < n; i++) lease.tick(humanActs, defending);
    }

    @Test
    void lastsForThePauseAfterACallAndThenEnds() {
        assertFalse(lease.isActive());
        lease.set(1800);
        ticks(400, false, false);
        lease.shorten(600); // the call is over, the model thinks
        ticks(599, false, false);
        assertTrue(lease.isActive());
        ticks(1, false, false);
        assertFalse(lease.isActive());
    }

    @Test
    void theEndOfACallDoesNotBringItBackAfterAStop() {
        lease.set(1800);
        lease.clear();
        lease.shorten(600);
        assertFalse(lease.isActive());
    }

    @Test
    void aFightIsNotLeftInTheMiddle() {
        lease.set(3);
        ticks(500, false, true);
        assertTrue(lease.isActive());
        ticks(AiLease.AFTER_FIGHT_TICKS, false, false);
        assertFalse(lease.isActive());
        ticks(1, false, true);
        assertFalse(lease.isActive(), "and a fight alone does not start it");
    }

    @Test
    void thePlayerTakesOverByHoldingAKeyForAMoment() {
        lease.set(600);
        ticks(AiLease.TAKEOVER_TICKS - 1, true, false);
        assertTrue(lease.isActive(), "a short tap changes nothing");
        ticks(1, true, false);
        assertFalse(lease.isActive());
        assertTrue(lease.humanPlays());

        lease.set(600); // the AI goes on in the background while the player walks
        ticks(20, true, false);
        assertFalse(lease.isActive());
        ticks(AiLease.HUMAN_PAUSE_TICKS + AiLease.TAKEOVER_TICKS, false, false);
        lease.set(600);
        assertTrue(lease.isActive(), "a new call after the player let go");
    }
}
