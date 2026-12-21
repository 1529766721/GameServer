package arena;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** 每个虚拟线程模拟一名主动输入的玩家，限定只连接本机。 */
public final class Robot {
  static void send(DataOutputStream out, Wire.Request r) throws IOException {
    var body = Wire.body(r);
    out.writeShort(Wire.MAGIC);
    out.writeByte(1);
    out.writeByte(0);
    out.writeInt(Wire.type(r.op()));
    out.writeInt(r.seq());
    out.writeInt(body.length);
    out.write(body);
    out.flush();
  }

  static JsonObject read(DataInputStream in) throws IOException {
    if (in.readUnsignedShort() != Wire.MAGIC
        || in.readUnsignedByte() != 1
        || in.readByte() != 1
        || in.readInt() != 4000) throw new IOException("响应头错误");
    in.readInt();
    int len = in.readInt();
    if (len < 0 || len > 65536) throw new IOException();
    return JsonParser.parseString(new String(in.readNBytes(len), UTF_8)).getAsJsonObject();
  }

  public static void main(String[] args) throws Exception {
    int n = args.length > 0 ? Integer.parseInt(args[0]) : 10;
    int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 30;
    if (n < 1 || n > 1000 || seconds < 1 || seconds > 1800) throw new IllegalArgumentException();
    var frames = new LongAdder();
    var joined = new LongAdder();
    var errors = new LongAdder();
    String run = UUID.randomUUID().toString().substring(0, 8);
    var timings = new ConcurrentLinkedQueue<Long>();
    try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < n; i++) {
        String name = "sim" + run + i;
        exec.execute(
            () -> {
              try (Socket s =
                  new Socket("127.0.0.1", Integer.parseInt(Application.env("TCP_PORT", "9090")))) {
                s.setSoTimeout(30000);
                var out = new DataOutputStream(s.getOutputStream());
                var in = new DataInputStream(s.getInputStream());
                send(
                    out,
                    new Wire.Request(
                        "register", name, UUID.randomUUID().toString(), 0, 0, 0, 0, false, false));
                int seq = 0;
                long start = 0, last = 0;
                while (start == 0 || System.nanoTime() - start < seconds * 1_000_000_000L) {
                  var packet = read(in);
                  switch (packet.get("type").getAsString()) {
                    case "welcome" ->
                        send(out, new Wire.Request("match", null, null, 0, 0, 0, 0, false, false));
                    case "start" -> {
                      joined.increment();
                      start = System.nanoTime();
                    }
                    case "frame", "delta" -> {
                      long now = System.nanoTime();
                      if (last != 0 && seq % 10 == 0) timings.add((now - last) / 1000);
                      last = now;
                      frames.increment();
                      send(
                          out,
                          new Wire.Request(
                              "input",
                              null,
                              null,
                              ++seq,
                              Math.cos(seq * .06),
                              Math.sin(seq * .06),
                              seq * .04 % 6.28,
                              true,
                              false));
                    }
                    case "end" -> {
                      return;
                    }
                    case "error", "kick" -> throw new IOException();
                  }
                }
              } catch (Exception e) {
                errors.increment();
              }
            });
        Thread.sleep(30);
      }
    }
    var sorted = timings.stream().mapToLong(Long::longValue).sorted().toArray();
    System.out.printf(
        "joined=%d frames=%d errors=%d sampledP99GapUs=%d%n",
        joined.sum(),
        frames.sum(),
        errors.sum(),
        sorted.length == 0 ? 0 : sorted[(int) ((sorted.length - 1) * .99)]);
    if (errors.sum() > 0 || joined.sum() != n) System.exit(1);
  }
}
