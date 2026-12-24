package arena;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** 每个玩家独立收包和定时发包，限定只连接本机。 */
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

  // 所有人共用同一测量窗口。直方图以毫秒为桶，避免保存每条快照的时间戳。
  static final class Window {
    final long start = System.nanoTime();
    final long end;
    final AtomicLongArray gaps = new AtomicLongArray(30001);
    final LongAdder frames = new LongAdder(), inputs = new LongAdder();
    final AtomicIntegerArray received;

    Window(int n, int seconds) {
      end = start + seconds * 1_000_000_000L;
      received = new AtomicIntegerArray(n);
    }

    void frame(int id, long now, long last) {
      if (now < start || now >= end) return;
      frames.increment();
      received.incrementAndGet(id);
      if (last >= start)
        gaps.incrementAndGet((int) Math.min(30000, (now - last + 999999) / 1000000));
    }

    int percentile(int p) {
      long count = 0;
      for (int i = 0; i < gaps.length(); i++) count += gaps.get(i);
      if (count == 0) return -1;
      long left = (count * p + 99) / 100;
      for (int i = 0; i < gaps.length(); i++) if ((left -= gaps.get(i)) <= 0) return i;
      return -1;
    }

    int minFrames() {
      int min = Integer.MAX_VALUE;
      for (int i = 0; i < received.length(); i++) min = Math.min(min, received.get(i));
      return min;
    }
  }

  private final String run = UUID.randomUUID().toString().substring(0, 8);
  private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
  private final AtomicInteger active = new AtomicInteger(), errors = new AtomicInteger();
  private final Semaphore admissions = new Semaphore(20);
  private volatile Window window;
  private volatile boolean stopping;

  private void fail(Exception e) {
    if (!stopping && errors.incrementAndGet() <= 3) System.err.println(e);
  }

  private void play(int id) {
    boolean admitted = false, started = false;
    Socket s = new Socket();
    sockets.add(s);
    try (s) {
      if (stopping) return;
      s.connect(new InetSocketAddress("127.0.0.1", Integer.parseInt(Application.env("TCP_PORT", "9090"))), 5000);
      s.setSoTimeout(30000);
      s.setTcpNoDelay(true);
      var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
      var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
      send(out, new Wire.Request("register", "sim" + run + id, UUID.randomUUID().toString(),
          0, 0, 0, 0, false, false));
      long last = Long.MIN_VALUE;
      while (!stopping) {
        var packet = read(in);
        switch (packet.get("type").getAsString()) {
          case "welcome" -> {
            admissions.release();
            admitted = true;
            send(out, new Wire.Request("match", null, null, 0, 0, 0, 0, false, false));
          }
          case "start" -> {
            started = true;
            active.incrementAndGet();
            Thread.startVirtualThread(() -> pump(s, out));
          }
          case "frame", "delta" -> {
            long now = System.nanoTime();
            Window w = window;
            if (w != null) w.frame(id, now, last);
            last = now;
          }
          case "end", "error", "kick" -> throw new IOException("未完成测量: " + packet.get("type"));
        }
      }
    } catch (Exception e) {
      fail(e);
    } finally {
      if (!admitted) admissions.release();
      if (started) active.decrementAndGet();
      sockets.remove(s);
    }
  }

  // 发送节奏不依赖收包。调度迟到时跳过已错过的时隙，避免集中补发。
  private void pump(Socket s, DataOutputStream out) {
    long period = 1_000_000_000L / 30;
    long next = System.nanoTime();
    try {
      for (int seq = 1; !stopping && !s.isClosed(); seq++) {
        send(out, new Wire.Request("input", null, null, seq, Math.cos(seq * .06),
            Math.sin(seq * .06), seq * .04 % 6.28, true, false));
        Window w = window;
        long now = System.nanoTime();
        if (w != null && now >= w.start && now < w.end) w.inputs.increment();
        next += period;
        if (next <= now) next += ((now - next) / period + 1) * period;
        TimeUnit.NANOSECONDS.sleep(next - now);
      }
    } catch (Exception e) {
      // 关闭套接字，让接收线程统一记录该连接的异常。
      try {
        s.close();
      } catch (IOException ignored) {
      }
    }
  }

  static int[] levels(String arg) {
    int[] values = Arrays.stream(arg.split(",", -1)).mapToInt(Integer::parseInt).toArray();
    int prev = 0;
    for (int v : values) {
      if (v <= prev || v > 1000) throw new IllegalArgumentException("人数需递增，范围 1..1000");
      prev = v;
    }
    return values;
  }

  private boolean run(int[] levels, int seconds, int warmup) throws Exception {
    try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        int launched = 0;
        for (int n : levels) {
          while (launched < n && errors.get() == 0) {
            if (!admissions.tryAcquire(35, TimeUnit.SECONDS)) throw new IOException("认证超时");
            int id = launched++;
            exec.execute(() -> play(id));
          }
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
          while (active.get() < n && errors.get() == 0 && System.nanoTime() < deadline)
            Thread.sleep(50);
          if (active.get() != n || errors.get() != 0) {
            System.err.printf("target=%d active=%d 入场未完成%n", n, active.get());
            return false;
          }
          Thread.sleep(warmup * 1000L);
          if (active.get() != n || errors.get() != 0) return false;
          System.out.println("begin=" + n);
          Window w = new Window(n, seconds);
          window = w;
          while (System.nanoTime() < w.end && errors.get() == 0) Thread.sleep(20);
          window = null;
          double playerSeconds = (double) n * seconds;
          boolean complete = errors.get() == 0 && active.get() == n && System.nanoTime() >= w.end;
          System.out.printf(Locale.ROOT,
              "target=%d active=%d complete=%s errors=%d frames=%d minFrames=%d inputHz=%.2f snapshotHz=%.2f p50Ms=%d p95Ms=%d p99Ms=%d%n",
              n, active.get(), complete, errors.get(), w.frames.sum(), w.minFrames(),
              w.inputs.sum()/playerSeconds, w.frames.sum()/playerSeconds,
              w.percentile(50), w.percentile(95), w.percentile(99));
          // 脚本采集完 /metrics 后再允许加人或关闭连接，避免末档在线人数提前下降。
          if ("1".equals(System.getenv("ROBOT_METRICS_ACK")) && System.in.read() != '+')
            throw new IOException("未收到指标采集确认");
          if (!complete || w.minFrames() == 0) return false;
        }
        return true;
      } finally {
        stopping = true;
        for (Socket s : sockets) {
          try {
            s.close();
          } catch (IOException ignored) {
          }
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    int[] levels = levels(args.length > 0 ? args[0] : "10");
    int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 30;
    int warmup = args.length > 2 ? Integer.parseInt(args[2]) : 3;
    if (seconds < 1 || seconds > 1800 || warmup < 0 || warmup > 300)
      throw new IllegalArgumentException();
    var test = new Robot();
    if (!test.run(levels, seconds, warmup)) {
      System.err.println("压测未完成，errors=" + test.errors.get());
      System.exit(1);
    }
  }
}
