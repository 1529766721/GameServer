package arena;

import static org.junit.jupiter.api.Assertions.*;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class WebGatewayTest {
  @Test
  void webSocketToTcpAndBack() throws Exception {
    exercise(false);
  }

  @Test
  void webSocketBinary() throws Exception {
    exercise(true);
  }

  private void exercise(boolean binary) throws Exception {
    try (var store = new Store("jdbc:h2:mem:webedge;MODE=MySQL", "sa", "", "");
         var arena = new Arena(store, 2, 0);
         var node = new Network(arena, "127.0.0.1", 0, 0);
         var edge = new Network(null, new Gateway("127.0.0.1:" + node.tcpPort, 10), "127.0.0.1", 0, 0);
         var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build()) {
      var messages = new LinkedBlockingQueue<String>();
      var ws = client.newWebSocketBuilder()
          .header("Origin", "http://127.0.0.1:" + edge.webPort)
          .buildAsync(URI.create("ws://127.0.0.1:" + edge.webPort + "/ws"), new WebSocket.Listener() {
            final StringBuilder buffer = new StringBuilder();
            final java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();

            public CompletionStage<?> onBinary(WebSocket socket, java.nio.ByteBuffer bytes, boolean last) {
              byte[] part = new byte[bytes.remaining()];
              bytes.get(part);
              body.writeBytes(part);
              if (last) {
                try {
                  var frame = Snapshot.decode(body.toByteArray());
                  messages.add(Arena.packet("binary", frame));
                } catch (java.io.IOException bad) {
                  messages.add(Arena.packet("invalid", false));
                }
                body.reset();
              }
              socket.request(1);
              return null;
            }
            public CompletionStage<?> onText(WebSocket socket, CharSequence text, boolean last) {
              buffer.append(text);
              if (last) {
                messages.add(buffer.toString());
                buffer.setLength(0);
              }
              socket.request(1);
              return null;
            }
          }).get(5, TimeUnit.SECONDS);
      try {
        ws.sendText("""
            {"op":"register","name":"player","password":"arena-test","binary":%s}
            """.formatted(binary), true).join();
        assertEquals("welcome", type(messages));
        ws.sendText("{\"op\":\"match\"}", true).join();
        assertEquals("waiting", type(messages));
        assertEquals("start", type(messages));
        assertEquals(binary ? "binary" : "frame", type(messages));
        ws.sendText("""
            {"op":"input","seq":1,"dx":1,"dy":0,"angle":0,"fire":true}
            """, true).join();
        assertEquals(binary ? "binary" : "delta", type(messages));
        for (int i = 0; i < 60; i++) if (type(messages).equals("saved")) return;
        fail("未收到结算确认");
      } finally {
        ws.abort();
      }
    }
  }

  private String type(BlockingQueue<String> messages) throws Exception {
    String packet = messages.poll(6, TimeUnit.SECONDS);
    assertNotNull(packet);
    return JsonParser.parseString(packet).getAsJsonObject().get("type").getAsString();
  }
}
