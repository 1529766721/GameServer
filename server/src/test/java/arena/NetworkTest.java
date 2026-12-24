package arena;

import static org.junit.jupiter.api.Assertions.*;

import java.io.*;
import java.net.*;
import org.junit.jupiter.api.Test;

class NetworkTest {
  @Test
  void realTcpMatchAndSettlement() throws Exception {
    try (var db = new Store("jdbc:h2:mem:network;MODE=MySQL", "sa", "", "");
        var arena = new Arena(db, 1, 0);
        var net = new Network(arena, "127.0.0.1", 0, 0);
        var socket = new Socket("127.0.0.1", net.tcpPort)) {
      socket.setSoTimeout(15000);
      var out = new DataOutputStream(socket.getOutputStream());
      var in = new DataInputStream(socket.getInputStream());
      TestWire.send(
          out, new Wire.Request("register", "player", "somepassword", 0, 0, 0, 0, false, false));
      assertEquals("welcome", TestWire.read(in).get("type").getAsString());
      TestWire.send(out, new Wire.Request("match", null, null, 0, 0, 0, 0, false, false));
      boolean start = false, full = false, delta = false, end = false, saved = false;
      for (int i = 0; i < 30 && !saved; i++) {
        var msg = TestWire.read(in);
        switch (msg.get("type").getAsString()) {
          case "start" -> start = true;
          case "frame" -> full = msg.getAsJsonObject("data").getAsJsonArray("players").size() == 10;
          case "delta" -> delta = true;
          case "end" -> end = true;
          case "saved" -> saved = true;
        }
      }
      assertTrue(start && full && delta && end && saved);
      assertEquals(0, arena.metrics().get("inBattle"));
      assertEquals(1, db.history("player").size());
    }
  }
}
