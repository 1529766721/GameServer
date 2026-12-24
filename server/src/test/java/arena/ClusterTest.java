package arena;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.io.*;
import java.net.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ClusterTest {
  @Test
  void routingAtTargetScale() {
    var endpoints = new StringJoiner(",");
    for (int i = 0; i < 400; i++) endpoints.add("zone-" + i + ":9090");
    var initial = new Gateway(endpoints.toString(), 5000);
    var extended = new Gateway(endpoints + ",zone-400:9090", 5000);
    int[] count = new int[400];
    for (int i = 0; i < 100_000; i++) {
      String name = "test" + i;
      int original = initial.zone(name);
      assertEquals(original, initial.zone(name.toUpperCase(Locale.ROOT)));
      int moved = extended.zone(name);
      assertTrue(moved == original || moved == 400);
      count[original]++;
    }
    var stats = Arrays.stream(count).summaryStatistics();
    System.out.println("100000 synthetic routing keys: " + stats);
    assertTrue(stats.getMax() < 350 && stats.getMin() > 150);
    assertThrows(IllegalArgumentException.class, () -> new Gateway("a:1,a:1", 1));
  }

  static class Client implements AutoCloseable {
    final Socket socket;
    final DataInputStream in;
    final DataOutputStream out;

    Client(int port) throws Exception {
      socket = new Socket("127.0.0.1", port);
      socket.setSoTimeout(10000);
      in = new DataInputStream(socket.getInputStream());
      out = new DataOutputStream(socket.getOutputStream());
    }

    void send(String op, String name) throws Exception {
      TestWire.send(out, new Wire.Request(op, name, name == null ? null : "demo-password",
          0, 0, 0, 0, false, false));
    }

    JsonObject until(String type) throws Exception {
      for (int i = 0; i < 150; i++) {
        var data = TestWire.read(in);
        String received = data.get("type").getAsString();
        if (received.equals("error")) fail(data.toString());
        if (type.equals(received)) return data;
      }
      throw new AssertionError(type);
    }

    public void close() throws IOException { socket.close(); }
  }

  @Test
  void differentGatewaysSameRoom() throws Exception {
    String host = "127.0.0.1";
    try (var db = new Store("jdbc:h2:mem:cluster;MODE=MySQL", "sa", "", "");
         var left = new Arena(db, 60, 0);
         var right = new Arena(db, 60, 0);
         var a = new Network(left, host, 0, 0);
         var b = new Network(right, host, 0, 0)) {
      String zones = host + ":" + a.tcpPort + "," + host + ":" + b.tcpPort;
      var router = new Gateway(zones, 100);
      try (var g1 = new Network(null, router, host, 0, 0);
           var g2 = new Network(null, new Gateway(zones, 100), host, 0, 0);
           var first = new Client(g1.tcpPort);
           var second = new Client(g2.tcpPort)) {
        first.send("register", "ALIce");
        first.until("welcome");
        first.send("match", null);
        var start = first.until("start").getAsJsonObject("data");
        first.until("frame");
        second.send("login", "alice");
        assertTrue(second.until("welcome").getAsJsonObject("data").get("returning").getAsBoolean());
        assertEquals(start.get("id"), second.until("start").getAsJsonObject("data").get("id"));
        second.until("frame");
        second.until("delta");
        assertEquals(1, left.rooms + right.rooms);
        assertEquals(1, (int) left.metrics().get("inBattle") + (int) right.metrics().get("inBattle"));
        assertEquals(1, router.zone("alice") == 0 ? left.users : right.users);
      }
    }
  }

  @Test
  void replayAfterCommitCannotAwardTwice() throws Exception {
    String url = "jdbc:h2:mem:retry;MODE=MySQL;DB_CLOSE_DELAY=-1";
    var rows = List.of(new Battle.Result("game", "player", 1, 0, 15));
    try (var db = new Store(url, "sa", "", "")) {
      assertTrue(db.login("player", "pass-123", true));
      db.stage("zone-a", rows);
      db.stage("zone-a", rows);
      assertTrue(db.pending("zone-b").isEmpty());
      assertTrue(db.settle(rows));
    }
    try (var db = new Store(url, "sa", "", "")) {
      assertEquals(List.of(rows), db.pending("zone-a"));
      db.complete("zone-a", rows);
      assertTrue(db.pending("zone-a").isEmpty());
      assertEquals(15, db.leaders().getFirst().points());
    }
  }
}
