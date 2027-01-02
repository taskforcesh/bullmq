package io.github.taskforcesh.bullmq.backend.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.lettuce.core.RedisException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.codec.RedisCodec;

/** Unit tests for {@link LettuceScriptExecutor} reply conversion and NOSCRIPT fallback branches. */
class LettuceScriptExecutorEdgeTest {

  private static final RedisCodec<byte[], String> STRING_CODEC =
      new RedisCodec<>() {
        @Override
        public ByteBuffer encodeKey(byte[] key) {
          return ByteBuffer.wrap(key);
        }

        @Override
        public byte[] decodeKey(ByteBuffer bytes) {
          return remaining(bytes);
        }

        @Override
        public ByteBuffer encodeValue(String value) {
          return ByteBuffer.wrap(value.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String decodeValue(ByteBuffer bytes) {
          return new String(remaining(bytes), StandardCharsets.UTF_8);
        }
      };

  private static final RedisCodec<String, String> MAP_CODEC =
      new RedisCodec<>() {
        @Override
        public ByteBuffer encodeKey(String key) {
          return ByteBuffer.wrap(key.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String decodeKey(ByteBuffer bytes) {
          return new String(remaining(bytes), StandardCharsets.UTF_8);
        }

        @Override
        public ByteBuffer encodeValue(String value) {
          return ByteBuffer.wrap(value.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String decodeValue(ByteBuffer bytes) {
          return new String(remaining(bytes), StandardCharsets.UTF_8);
        }
      };

  private RedisConnection connection;
  private LuaScriptRegistry registry;
  private LettuceScriptExecutor executor;

  @BeforeEach
  void setUp() {
    connection = mock(RedisConnection.class);
    registry = new LuaScriptRegistry();
    executor = new LettuceScriptExecutor(connection, registry);
  }

  private static byte[] remaining(ByteBuffer bytes) {
    byte[] out = new byte[bytes.remaining()];
    bytes.get(out);
    return out;
  }

  private static byte[] utf8(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static List<byte[]> bytesList(String... values) {
    return java.util.Arrays.stream(values).map(LettuceScriptExecutorEdgeTest::utf8).toList();
  }

  private void stubEvalSha(Object result) {
    when(connection.evalSha(anyString(), any(ScriptOutputType.class), anyList(), anyList()))
        .thenReturn(result);
  }

  @Test
  void evalShaDecodesListElementBytesAndDirectByteBuffer() {
    stubEvalSha(List.of(utf8("hello")));
    assertThat(executor.evalSha("getCounts", STRING_CODEC, List.of(), List.of()))
        .isEqualTo("hello");

    stubEvalSha(ByteBuffer.wrap(utf8("direct")));
    assertThat(executor.evalSha("getCounts", STRING_CODEC, List.of(), List.of()))
        .isEqualTo("direct");
  }

  @Test
  void evalShaListDecodesListsAndSingleValues() {
    List<Object> listResult = new ArrayList<>();
    listResult.add(utf8("one"));
    listResult.add(7);
    stubEvalSha(listResult);

    assertThat(
            new ArrayList<Object>(
                executor.evalShaList("getCounts", STRING_CODEC, List.of(), List.of())))
        .containsExactly("one", 7);

    stubEvalSha(utf8("scalar"));
    assertThat(executor.evalShaList("getCounts", STRING_CODEC, List.of(), List.of()))
        .containsExactly("scalar");
  }

  @Test
  void evalShaMapDecodesByteAndPlainKeysAndValues() {
    Map<Object, Object> raw = new LinkedHashMap<>();
    raw.put(utf8("k1"), utf8("v1"));
    raw.put("k2", 9);
    stubEvalSha(raw);

    Map<String, String> decoded = executor.evalShaMap("getCounts", MAP_CODEC, List.of(), List.of());
    assertThat(decoded).containsEntry("k1", "v1");
    assertThat((Object) decoded.get("k2")).isEqualTo(9);

    stubEvalSha("not-a-map");
    assertThat(executor.evalShaMap("getCounts", MAP_CODEC, List.of(), List.of())).isEmpty();

    stubEvalSha(null);
    assertThat(executor.evalShaMap("getCounts", MAP_CODEC, List.of(), List.of())).isEmpty();
  }

  @Test
  void evalShaIntegerHandlesNullAndNonNoscriptErrors() {
    stubEvalSha(null);
    assertThat(executor.evalShaInteger("getCounts", List.of(), List.of())).isZero();

    when(connection.evalSha(anyString(), any(ScriptOutputType.class), anyList(), anyList()))
        .thenThrow(new RedisException("ERR unexpected"));
    assertThatThrownBy(() -> executor.evalShaInteger("getCounts", List.of(), List.of()))
        .isInstanceOf(RedisException.class)
        .hasMessageContaining("ERR unexpected");
  }

  @Test
  void evalShaIntegerFallsBackOnNoscriptIncludingNullReply() {
    when(connection.evalSha(anyString(), any(ScriptOutputType.class), anyList(), anyList()))
        .thenThrow(new RedisException("NOSCRIPT No matching script"));
    when(connection.eval(anyString(), any(ScriptOutputType.class), anyList(), anyList()))
        .thenReturn(null);

    assertThat(executor.evalShaInteger("getCounts", List.of(), List.of())).isZero();
  }

  @Test
  void rawAndStringHelpersDelegateWithStringKeysAndArgs() {
    stubEvalSha(List.of(utf8("raw-first"), utf8("raw-second")));

    assertThat((byte[]) executor.evalShaRawString("getCounts", List.of("k"), List.of("a")))
        .isEqualTo(utf8("raw-first"));
    assertThat(executor.evalShaRawFullString("getCounts", List.of("k"), List.of("a")))
        .isInstanceOf(List.class);

    stubEvalSha(utf8("string-value"));
    assertThat(executor.evalShaString("getCounts", List.of("k"), List.of("a")))
        .isEqualTo("string-value");
  }

  @Test
  void stringAndLongListConversionsHandleNullScalarAndMixedItems() {
    stubEvalSha(null);
    assertThat(executor.evalShaStringList("getCounts", List.of(), List.of())).isEmpty();
    assertThat(executor.evalShaLongList("getCounts", List.of(), List.of())).isEmpty();

    List<Object> mixed = new ArrayList<>();
    mixed.add(utf8("a"));
    mixed.add(null);
    mixed.add(3);
    mixed.add("12");
    stubEvalSha(mixed);

    List<String> strings = executor.evalShaStringList("getCounts", List.of(), List.of());
    assertThat(strings).containsExactly("a", null, "3", "12");

    List<Object> numeric = new ArrayList<>();
    numeric.add(utf8("7"));
    numeric.add(null);
    numeric.add(3);
    numeric.add("12");
    stubEvalSha(numeric);

    List<Long> longs = executor.evalShaLongList("getCounts", List.of(), List.of());
    assertThat(longs).containsExactly(7L, null, 3L, 12L);

    stubEvalSha(utf8("7"));
    assertThat(executor.evalShaStringList("getCounts", List.of(), List.of())).containsExactly("7");
    assertThat(executor.evalShaLongList("getCounts", List.of(), List.of())).containsExactly(7L);

    stubEvalSha(42);
    assertThat(executor.evalShaStringList("getCounts", List.of(), List.of())).containsExactly("42");
    assertThat(executor.evalShaLongList("getCounts", List.of(), List.of())).containsExactly(42L);
  }

  @Test
  void stringMapConversionsHandleNullNonMapAndMixedEntries() {
    stubEvalSha(null);
    assertThat(executor.evalShaStringMap("getCounts", List.of(), List.of())).isEmpty();

    stubEvalSha("not-a-map");
    assertThat(executor.evalShaStringMap("getCounts", List.of(), List.of())).isEmpty();

    Map<Object, Object> raw = new LinkedHashMap<>();
    raw.put(utf8("key"), utf8("value"));
    raw.put("plain", 5);
    stubEvalSha(raw);

    Map<String, String> converted = executor.evalShaStringMap("getCounts", List.of(), List.of());
    assertThat(converted).containsEntry("key", "value").containsEntry("plain", "5");
  }

  @Test
  void evalShaFallbackInvalidatesRegistryAndPropagatesOtherErrors() {
    registry.markLoaded("getCounts");
    when(connection.evalSha(anyString(), any(ScriptOutputType.class), anyList(), anyList()))
        .thenThrow(new RedisException("NOSCRIPT No matching script"));
    when(connection.eval(anyString(), any(ScriptOutputType.class), anyList(), anyList()))
        .thenReturn(List.of(utf8("after-fallback")));

    assertThat(executor.evalSha("getCounts", STRING_CODEC, List.of(), List.of()))
        .isEqualTo("after-fallback");
    assertThat(registry.isLoaded("getCounts")).isFalse();

    when(connection.evalSha(anyString(), any(ScriptOutputType.class), anyList(), anyList()))
        .thenThrow(new RedisException("ERR failure"));
    assertThatThrownBy(() -> executor.evalSha("getCounts", STRING_CODEC, List.of(), List.of()))
        .isInstanceOf(RedisException.class)
        .hasMessageContaining("ERR failure");
  }

  @Test
  void privateDecodeListHandlesNullScalarAndUnknownValues() throws Exception {
    Method decodeList =
        LettuceScriptExecutor.class.getDeclaredMethod("decodeList", Object.class, RedisCodec.class);
    decodeList.setAccessible(true);

    assertThat((List<?>) decodeList.invoke(executor, null, STRING_CODEC)).isEmpty();
    assertThat((List<Object>) decodeList.invoke(executor, utf8("single"), STRING_CODEC))
        .containsExactly("single");
    assertThat((List<?>) decodeList.invoke(executor, 99, STRING_CODEC)).isEmpty();
  }

  @Test
  void asyncExecutionAndGettersWork() {
    stubEvalSha(List.of(utf8("async")));

    assertThat(
            executor
                .evalShaAsync("getCounts", STRING_CODEC, List.of(), List.of())
                .toCompletableFuture()
                .join())
        .isEqualTo("async");
    assertThat(executor.getConnection()).isSameAs(connection);
    assertThat(executor.getRegistry()).isSameAs(registry);
  }
}
