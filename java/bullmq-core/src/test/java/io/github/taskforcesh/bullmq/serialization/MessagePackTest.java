package io.github.taskforcesh.bullmq.serialization;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MessagePackTest {

    @Test
    void testMsgPackSerialization() {
        MessagePackSerializer serializer = new MessagePackSerializer();
        System.out.println("MsgPack available: " + MessagePackSerializer.isMsgPackAvailable());

        List<Object> argsArray = new ArrayList<>();
        argsArray.add("bull");
        argsArray.add("test-id");
        argsArray.add("test-job");
        argsArray.add(System.currentTimeMillis());
        argsArray.add("");
        argsArray.add("");
        argsArray.add(null);
        argsArray.add("");
        argsArray.add("");
        argsArray.add(false);

        byte[] result = serializer.serialize(argsArray);
        System.out.println("Length: " + result.length);
        System.out.print("First 30 bytes: ");
        for (int i = 0; i < Math.min(30, result.length); i++) {
            System.out.printf("%02x ", result[i] & 0xff);
        }
        System.out.println();

        // Verify it's MessagePack (not JSON)
        // MessagePack array starts with 0x9n (fixarray) or 0xdc/0xdd (array 16/32)
        // JSON array starts with '['
        assertNotEquals('[', (char)result[0], "Should be MessagePack binary format, not JSON");

        // Also test deserialize
        List<?> deserialized = serializer.deserialize(result, List.class);
        System.out.println("Deserialized: " + deserialized);
        assertEquals(10, deserialized.size());
        assertEquals("bull", deserialized.get(0));
    }
}