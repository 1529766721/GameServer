package arena;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** 每个玩家独立收包和定时发包，默认只连接本机，集群任务仅使用专用测试命名空间的服务。 */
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

  record Message(JsonObject json, Battle.Frame frame) {
    String type() { return frame == null ? json.get("type").getAsString() : "frame"; }
  }

  static JsonObject read(DataInputStream in) throws IOException {
    Message message = receive(in);
    if (message.frame() != null) throw new IOException("需要 JSON 控制包");
    return message.json();
  }

  static Message receive(DataInputStream in) throws IOException {
    if (in.readUnsignedShort() != Wire.MAGIC
        || in.readUnsignedByte() != 1
        || in.readByte() != 1) throw new IOException("响应头错误");
    int type = in.readInt();
    in.readInt();
    int len = in.readInt();
    if (len < 0 || len > 65536) throw new IOException();
    var data = in.readNBytes(len);
    if (data.length != len) throw new EOFException();
    if (type == Snapshot.TYPE) return new Message(null, Snapshot.decode(data));
    if (type != 4000) throw new IOException("响应类型未知");
    return new Message(JsonParser.parseString(new String(data, UTF_8)).getAsJsonObject(), null);
  }

  // 所有人共用同一测量窗口。直方图以毫秒为桶，避免保存每条快照的时间戳。
  static final class Window {
    final long start = System.nanoTime();
    final long end;
    final AtomicLongArray gaps = new AtomicLongArray(30001);
    final LongAdder frames = new LongAdder(), inputs = new LongAdder();
    final AtomicIntegerArray received;
    // 每个 id 只有一个收包线程。只统计窗口内本人 ack 的严格增长，排除预热残留。
    final AtomicIntegerArray lastAck;
    final AtomicLongArray progressed, longestPause;

    void acknowledge(int id, long now, int ack) throws IOException {
      if (now < start || now >= end) return;
      int previous = lastAck.getAndSet(id, ack);
      if (previous < 0) return;
      if (ack < previous) throw new IOException("输入确认倒退");
      if (ack == previous) return;
      long last = progressed.getAndSet(id, now);
      longestPause.set(id, Math.max(longestPause.get(id), now - last));
    }

    int responsive() {
      int count = 0;
      for (int i = 0; i < received.length(); i++) {
        long last = progressed.get(i);
        if (last > start && Math.max(longestPause.get(i), end - last) <= 10_000_000_000L)
          count++;
      }
      return count;
    }

    Window(int n, int seconds) {
      end = start + seconds * 1_000_000_000L;
      received = new AtomicIntegerArray(n);
      lastAck = new AtomicIntegerArray(n);
      progressed = new AtomicLongArray(n);
      longestPause = new AtomicLongArray(n);
      for (int i = 0; i < n; i++) {
        lastAck.set(i, -1);
        progressed.set(i, start);
      }
    }

    void frame(int id, long now, long last) {
      if (now < start || now >= end) return;
      frames.increment();
      received.incrementAndGet(id);
      if (last >= start)
        gaps.incrementAndGet((int) Math.min(30000, (now - last + 999999) / 1000000));
    }

    Map<Integer, Long> histogram() {
      Map<Integer, Long> buckets = new TreeMap<>();
      for (int i = 0; i < gaps.length(); i++) {
        long count = gaps.get(i);
        if (count > 0) buckets.put(i, count);
      }
      return buckets;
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

  private final boolean binary = Boolean.parseBoolean(Application.env("ROBOT_BINARY", "true"));
  private final long scheduled = Long.parseLong(Application.env("BENCH_START", "0"));
  private final String run = UUID.randomUUID().toString().substring(0, 8);
  // 本地集群压测可按完整十人组均匀落区，避免机器人补位改变负载。
  private final String endpoints = Application.env("ROBOT_ZONES", "");
  private final Gateway routes = endpoints.isEmpty() ? null : new Gateway(endpoints, 1);
  private int serial;

  private String account(int id) {
    if (routes == null) return "sim" + run + id;
    int target = id / 10 % endpoints.split(",").length;
    String account;
    do {
      account = "sim" + run + Integer.toString(serial++, 36);
    } while (routes.zone(account) != target);
    return account;
  }

  private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
  private final AtomicInteger active = new AtomicInteger(), errors = new AtomicInteger();
  private final Semaphore admissions = new Semaphore(20);
  private volatile Window window;
  private volatile boolean stopping;

  private void fail(Exception e) {
    if (!stopping && errors.incrementAndGet() <= 3) System.err.println(e);
  }

  private void play(int id, String account) {
    boolean admitted = false, started = false;
    Socket s = new Socket();
    sockets.add(s);
    try (s) {
      if (stopping) return;
      var target = scheduled == 0
          ? new InetSocketAddress("127.0.0.1", Integer.parseInt(Application.env("TCP_PORT", "9090")))
          : new InetSocketAddress("arena-edge.arena-bench.svc", 9090);
      s.connect(target, 5000);
      s.setSoTimeout(30000);
      s.setTcpNoDelay(true);
      var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
      var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
      send(out, new Wire.Request("register", account, UUID.randomUUID().toString(),
          0, 0, 0, 0, false, false, binary));
      long last = Long.MIN_VALUE;
      while (!stopping) {
        var packet = receive(in);
        switch (packet.type()) {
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
            if ((packet.frame() != null) != binary) throw new IOException("快照协商不一致");
            long now = System.nanoTime();
            Window w = window;
            if (w != null) {
              if (binary) {
                int ack = -1;
                for (var player : packet.frame().players())
                  if (account.equals(player.name())) { ack = player.ack(); break; }
                if (ack < 0) throw new IOException("快照缺少本人或确认号无效");
                w.acknowledge(id, now, ack);
              }
              w.frame(id, now, last);
            }
            last = now;
          }
          case "end", "error", "kick" -> throw new IOException("未完成测量: " + packet.type());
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
    if (scheduled != 0 && (!"arena-bench".equals(Application.env("BENCH_NAMESPACE", ""))
        || System.getenv("KUBERNETES_SERVICE_HOST") == null || levels.length != 1
        || scheduled <= System.currentTimeMillis()/1000 || scheduled > System.currentTimeMillis()/1000 + 1800))
      throw new IllegalArgumentException("集群压测需要 arena-bench 命名空间及统一的未来采样时间");
    boolean quality = true;
    try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        int launched = 0;
        for (int n : levels) {
          while (launched < n && errors.get() == 0) {
            if (!admissions.tryAcquire(35, TimeUnit.SECONDS)) throw new IOException("认证超时");
            int id = launched++;
            String name = account(id);
            exec.execute(() -> play(id, name));
            if (scheduled != 0) Thread.sleep(100);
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
          if (scheduled != 0) {
            long delay = scheduled * 1000 - System.currentTimeMillis();
            if (delay < 0) throw new IOException("错过集群采样时间");
            Thread.sleep(delay);
            if (System.currentTimeMillis() - scheduled * 1000 > 250 || errors.get() != 0)
              throw new IOException("集群时钟偏差或连接异常");
          }
          System.out.println("begin=" + n);
          long startedMs = System.currentTimeMillis();
          Window w = new Window(n, seconds);
          window = w;
          while (System.nanoTime() < w.end && errors.get() == 0) Thread.sleep(20);
          window = null;
          double playerSeconds = (double) n * seconds;
          boolean complete = errors.get() == 0 && active.get() == n && System.nanoTime() >= w.end;
          int responsive = w.responsive();
          if (binary && seconds >= 10) complete &= responsive == n;
          System.out.printf(Locale.ROOT,
              "target=%d active=%d complete=%s errors=%d frames=%d minFrames=%d responsive=%d inputHz=%.2f snapshotHz=%.2f p50Ms=%d p95Ms=%d p99Ms=%d%n",
              n, active.get(), complete, errors.get(), w.frames.sum(), w.minFrames(), responsive,
              w.inputs.sum()/playerSeconds, w.frames.sum()/playerSeconds,
              w.percentile(50), w.percentile(95), w.percentile(99));
          if (scheduled != 0 || "1".equals(System.getenv("ROBOT_REPORT"))) {
            var report = new LinkedHashMap<String, Object>();
            report.put("job", Application.env("BENCH_JOB", "local"));
            report.put("worker", Integer.parseInt(Application.env("JOB_COMPLETION_INDEX", "0")));
            report.put("scheduled", scheduled);
            report.put("startMs", startedMs);
            report.put("seconds", seconds);
            report.put("target", n);
            report.put("active", active.get());
            report.put("responsive", responsive);
            report.put("complete", complete);
            report.put("binary", binary);
            report.put("errors", errors.get());
            report.put("inputs", w.inputs.sum());
            report.put("frames", w.frames.sum());
            report.put("minFrames", w.minFrames());
            report.put("gapsMs", w.histogram());
            System.out.println("ARENA_SAMPLE " + new Gson().toJson(report));
          }
          // 脚本采集完 /metrics 后再允许加人或关闭连接，避免末档在线人数提前下降。
          if ("1".equals(System.getenv("ROBOT_METRICS_ACK")) && System.in.read() != '+')
            throw new IOException("未收到指标采集确认");
          if (!complete || w.minFrames() == 0) return false;
          if (scheduled != 0)
            quality &= w.inputs.sum() >= 29.5 * playerSeconds && w.minFrames() >= 14.5 * seconds
                && w.percentile(99) > 0 && w.percentile(99) <= 100;
        }
        return quality;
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
