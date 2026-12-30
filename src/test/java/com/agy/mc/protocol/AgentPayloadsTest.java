package com.agy.mc.protocol;

import com.agy.mc.protocol.AgentPayloads.AgentImagePart;
import com.agy.mc.protocol.AgentPayloads.AgentRequest;
import com.agy.mc.protocol.AgentPayloads.AgentResponse;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgentPayloadsTest {

    @Test
    void packetsSurviveTheTrip() {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        AgentRequest request = new AgentRequest(300, "goto", "{\"x\":1,\"name\":\"鑽石\"}");
        AgentRequest.CODEC.encode(buf, request);
        assertEquals(request, AgentRequest.CODEC.decode(buf));

        AgentResponse response = new AgentResponse(300, "{\"done\":true}");
        AgentResponse.CODEC.encode(buf, response);
        assertEquals(response, AgentResponse.CODEC.decode(buf));

        AgentImagePart part = new AgentImagePart(300, new byte[]{1, 2, 3});
        AgentImagePart.CODEC.encode(buf, part);
        assertArrayEquals(part.data(), AgentImagePart.CODEC.decode(buf).data());
        assertEquals(0, buf.readableBytes());
    }

    @Test
    void anOversizedImagePartIsRejected() {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        AgentImagePart.CODEC.encode(buf, new AgentImagePart(1, new byte[AgentImagePart.MAX_BYTES + 1]));
        assertThrows(DecoderException.class, () -> AgentImagePart.CODEC.decode(buf));
    }
}
