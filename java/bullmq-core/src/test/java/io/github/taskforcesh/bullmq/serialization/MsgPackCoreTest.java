package io.github.taskforcesh.bullmq.serialization;

import org.junit.jupiter.api.Test;
import org.msgpack.core.MessagePack;
import org.msgpack.core.MessagePacker;
import org.msgpack.core.MessageUnpacker;
import org.msgpack.value.Value;
import org.msgpack.value.ValueFactory;
import org.msgpack.value.ArrayValue;
import org.msgpack.value.StringValue;
import org.msgpack.value.IntegerValue;
import org.msgpack.value.BooleanValue;
import org.msgpack.value.NilValue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MsgPackCoreTest {

    @Test
    void testMsgPackCore() throws IOException {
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
        
        // Serialize using msgpack-core
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        MessagePacker packer = MessagePack.newDefaultPacker(baos);
        
        packer.packArrayHeader(argsArray.size());
        for (Object obj : argsArray) {
            if (obj instanceof String) {
                packer.packString((String) obj);
            } else if (obj instanceof Long) {
                packer.packLong((Long) obj);
            } else if (obj instanceof Boolean) {
                packer.packBoolean((Boolean) obj);
            } else if (obj == null) {
                packer.packNil();
            } else {
                packer.packString(obj.toString());
            }
        }
        packer.close();
        
        byte[] result = baos.toByteArray();
        System.out.println("MsgPack Core Length: " + result.length);
        System.out.print("First 30 bytes: ");
        for (int i = 0; i < Math.min(30, result.length); i++) {
            System.out.printf("%02x ", result[i] & 0xff);
        }
        System.out.println();
        
        // Deserialize
        MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(result);
        int arraySize = unpacker.unpackArrayHeader();
        System.out.println("Array size: " + arraySize);
        
        List<Object> deserialized = new ArrayList<>();
        for (int i = 0; i < arraySize; i++) {
            Value value = unpacker.unpackValue();
            if (value.isStringValue()) {
                deserialized.add(value.asStringValue().asString());
            } else if (value.isIntegerValue()) {
                deserialized.add(value.asIntegerValue().toLong());
            } else if (value.isBooleanValue()) {
                deserialized.add(value.asBooleanValue().getBoolean());
            } else if (value.isNilValue()) {
                deserialized.add(null);
            } else {
                deserialized.add(value.toString());
            }
        }
        unpacker.close();
        
        System.out.println("Deserialized: " + deserialized);
        assertEquals(10, deserialized.size());
        assertEquals("bull", deserialized.get(0));
        assertEquals("test-id", deserialized.get(1));
        assertEquals("test-job", deserialized.get(2));
        assertEquals(false, deserialized.get(9));
    }
}
