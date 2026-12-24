package arena;

import static org.junit.jupiter.api.Assertions.*;

import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class SnapshotTest {
  @Test
  void exactFieldsAndBounds() throws IOException {
    var player = new Battle.View("abcdefghijklmnop", 1, 1200, 720, 100, 12, -3.141,
        50000, 71000, 150, 36, Integer.MAX_VALUE);
    var bot = new Battle.View("@BOT1", 0, 1, 2, 0, 0, .312, 7, 1, 140, 1, 0);
    var frame = new Battle.Frame(108000, 0, 65536, 2, List.of(player, bot),
        List.of(new Battle.Shot(90909, 400, 600, 1)));
    var data = Snapshot.encode(frame);
    assertEquals(frame, Snapshot.decode(data));
    for (int n = 0; n < data.length; n++) {
      byte[] fragment = Arrays.copyOf(data, n);
      assertThrows(IOException.class, () -> Snapshot.decode(fragment));
    }
    assertThrows(IOException.class, () -> Snapshot.decode(Arrays.copyOf(data, data.length + 1)));
    data[0] = 99;
    assertThrows(IOException.class, () -> Snapshot.decode(data));
  }

  @Test
  void fullRoomWithBullets() throws IOException {
    var names = java.util.stream.IntStream.range(0, 10).mapToObj(i -> "player" + i).toList();
    Battle game = new Battle("demo", names, 10);
    long binary = 0, json = 0;
    for (int i = 1; i <= 300; i++) {
      for (var n : names) game.accept(n, new Battle.Input(i, 0, 1, .2, true, false));
      game.step();
      if (i % 2 != 0) continue;
      var frame = game.frame();
      byte[] packet = Snapshot.encode(frame);
      binary += packet.length;
      json += Arena.packet("frame", frame).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
      assertEquals(frame, Snapshot.decode(packet));
    }
    System.out.printf("same-frame full binary=%d full JSON=%d%n", binary, json);
    assertTrue(binary * 2 < json);
  }

  @Test
  void mixedProtocolsInOneRoom() throws Exception {
    String host = "127.0.0.1";
    try (var db = new Store("jdbc:h2:mem:mixed;MODE=MySQL", "sa", "", "");
         var arena = new Arena(db, 60, 2500);
         var node = new Network(arena, host, 0, 0);
         var gateway = new Network(null, new Gateway(host + ":" + node.tcpPort, 2), host, 0, 0);
         var old = new ClusterTest.Client(gateway.tcpPort);
         var modern = new ClusterTest.Client(gateway.tcpPort)) {
      old.send("register", "old");
      old.until("welcome");
      TestWire.send(modern.out, new Wire.Request("register", "new", "demo-password", 0,
          0, 0, 0, false, false, true));
      modern.until("welcome");
      old.send("match", null);
      modern.send("match", null);
      var start = old.until("start").get("data");
      assertEquals(start, modern.until("start").get("data"));
      var legacy = old.until("frame").get("data");
      var compact = TestWire.receive(modern.in).frame();
      assertEquals(Arena.JSON.fromJson(legacy, Battle.Frame.class), compact);
      old.until("delta");
      assertTrue(TestWire.receive(modern.in).frame().tick() > compact.tick());
    }
  }
}
