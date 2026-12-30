package com.agy.mc.network;

import com.agy.mc.network.TerminalPayloads.TerminalInputPayload;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class TerminalInputPayloadTest {

    @Test
    void splitsLargePastesIntoPacketsTheServerAccepts() {
        for (int size : new int[]{0, 1, 16384, 16385, 50000}) {
            byte[] input = new byte[size];
            new Random(size).nextBytes(input);
            List<TerminalInputPayload> packets = TerminalInputPayload.split(input);

            ByteArrayOutputStream joined = new ByteArrayOutputStream();
            for (TerminalInputPayload packet : packets) {
                assertTrue(packet.data().length <= TerminalInputPayload.MAX_BYTES);
                joined.writeBytes(packet.data());
            }
            assertEquals((size + 16383) / 16384, packets.size());
            assertArrayEquals(input, joined.toByteArray());
        }
    }
}
