package arena;

import static arena.Application.*;
import static java.util.concurrent.TimeUnit.*;

import com.google.gson.Gson;
import io.netty.channel.Channel;
import io.netty.buffer.Unpooled;
import io.netty.buffer.ByteBuf;
import static java.nio.charset.StandardCharsets.UTF_8;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

final class Arena implements AutoCloseable {
  static final Gson JSON = new Gson();

  static class Peer {
    final Channel channel;
    final boolean web;
    volatile RoomInputs<Peer> inputs;
    volatile String name;
    volatile boolean working, binary;
    long deadline;
    int rate;

    Peer(Channel ch, boolean web) {
      channel = ch;
      this.web = web;
    }

    void send(String type, Object data) {
      raw(packet(type, data));
    }

    void raw(String json) { raw(json.getBytes(UTF_8)); }

    void raw(byte[] json) { write(json, false); }

    void write(byte[] data, boolean compact) {
      if (!channel.isActive()) return;
      if (!channel.isWritable()) {
        channel.close();
        return;
      }
      if (web) {
        var buffer = Unpooled.wrappedBuffer(data);
        channel.writeAndFlush(compact ? new BinaryWebSocketFrame(buffer) : new TextWebSocketFrame(buffer));
      } else channel.writeAndFlush(Wire.encode(channel, data, compact ? Snapshot.TYPE : 4000));
    }
  }

  static String packet(String type, Object data) {
    return JSON.toJson(Map.of("type", type, "data", data));
  }

  private final Store store;
  private final ScheduledExecutorService health = Executors.newSingleThreadScheduledExecutor();
  private volatile boolean dbReady = true, draining;
  private final String pauseFile = env("MAINTENANCE_FILE", "");
  private volatile boolean maintenance;
  private final int drainSeconds = Integer.parseInt(env("DRAIN_SECONDS", "0"));

  boolean ready() {
    return dbReady && !draining;
  }

  private void releaseQueue() {
    for (String name : waiting.keySet()) {
      Peer peer = online.get(name);
      if (peer != null) {
        peer.send("lobby", true);
        peer.send("error", "区服维护中");
      }
    }
    waiting.clear();
    queued = 0;
  }

  // ConfigMap 由 kubelet 原子替换。暂停期间仍允许局内玩家重连。
  private void refreshHealth() {
    if (!pauseFile.isBlank()) {
      try {
        String flag = java.nio.file.Files.readString(java.nio.file.Path.of(pauseFile)).trim();
        boolean pause = !"false".equalsIgnoreCase(flag);
        if (pause != maintenance) lobby.execute(() -> {
          maintenance = pause;
          if (pause) releaseQueue();
        });
      } catch (java.io.IOException e) {
        System.err.println("无法读取维护配置，保留现有状态");
      }
    }
    dbReady = store.available();
  }

  // 在大厅线程封住匹配入口，等待最后一场结算提交后再关闭 Netty。
  void drain() {
    if (drainSeconds <= 0 || lobby.isShutdown()) return;
    long deadline = System.nanoTime() + SECONDS.toNanos(drainSeconds);
    try {
      lobby.submit(() -> {
        draining = true;
        releaseQueue();
      }).get(drainSeconds, SECONDS);
      while (System.nanoTime() < deadline) {
        if (lobby.submit(() -> rooms == 0 && outstanding.get() == 0).get(1, SECONDS)) return;
        MILLISECONDS.sleep(200);
      }
      System.err.println("区服排空超时 " + zone);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException e) {
      System.err.println("大厅排空失败 " + e);
    }
  }
  private final ScheduledExecutorService lobby =
      Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("lobby").factory());
  private final ThreadPoolExecutor io =
      new ThreadPoolExecutor(4, 4, 0, SECONDS, new ArrayBlockingQueue<>(256));
  private final String zone = env("ZONE_ID", "local");
  private final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor();
  private final AtomicInteger outstanding = new AtomicInteger();
  private final AtomicInteger inBattle = new AtomicInteger();
  private final long bootMillis = System.currentTimeMillis();
  private final Map<String, Peer> online = new HashMap<>();
  private final Map<String, Room> routes = new HashMap<>();
  private final LinkedHashMap<String, Long> waiting = new LinkedHashMap<>();
  private final Shard[] shards = new Shard[Integer.parseInt(env("SHARDS", "2"))];
  private final int seconds;
  private final long waitMs;
  private final LongAdder frames = new LongAdder(),
      slow = new LongAdder(),
      droppedInputs = new LongAdder(),
      failed = new LongAdder();
  private final AtomicLong maxMicros = new AtomicLong();
  private final int maxRooms = positive("MAX_ROOMS", 10000);
  private final int maxOnline = positive("MAX_ONLINE", 100000);
  private final int batch = positive("MATCH_BATCH", 32);
  private final LongAdder rounds = new LongAdder(), sentBytes = new LongAdder();
  private volatile int queued;
  private int cursor;

  private static int positive(String key, int fallback) {
    int v = Integer.parseInt(env(key, Integer.toString(fallback)));
    if (v <= 0) throw new IllegalArgumentException(key);
    return v;
  }
  volatile int users, rooms;

  Arena(Store store) {
    this(
        store,
        Integer.parseInt(env("GAME_SECONDS", "300")),
        Long.parseLong(env("MATCH_WAIT_MS", "6000")));
  }

  Arena(Store store, int seconds, long waitMs) {
    this.seconds = seconds;
    this.waitMs = waitMs;
    this.store = store;
    if (shards.length < 1 || seconds < 1 || seconds > 3600) throw new IllegalArgumentException();
    if (drainSeconds < 0 || drainSeconds > 7200) throw new IllegalArgumentException("DRAIN_SECONDS");
    Arrays.setAll(shards, Shard::new);
    maintenance = !pauseFile.isBlank();
    health.scheduleWithFixedDelay(this::refreshHealth, 0, 5, SECONDS);
    writer.scheduleWithFixedDelay(this::recover, 0, 15, SECONDS);
    lobby.scheduleAtFixedRate(this::match, 100, 100, MILLISECONDS);
  }

  Map<String, Object> metrics() {
    return Map.ofEntries(
        Map.entry("online", users),
        Map.entry("maintenance", maintenance),
        Map.entry("draining", draining),
        Map.entry("databaseReady", dbReady),
        Map.entry("inBattle", inBattle.get()),
        Map.entry("bootMillis", bootMillis),
        Map.entry("rooms", rooms),
        Map.entry("waiting", queued),
        Map.entry("settling", outstanding.get()),
        Map.entry("shardRounds", rounds.sum()),
        Map.entry("snapshotPayloadBytes", sentBytes.sum()),
        Map.entry("roomTicks", frames.sum()),
        Map.entry("slowShards", slow.sum()),
        Map.entry("maxShardMicros", maxMicros.get()),
        Map.entry("droppedInputs", droppedInputs.sum()),
        Map.entry("failedSettlements", failed.sum()));
  }

  void enqueue(RoomInputs<Peer> inputs, Peer p, Battle.Input input) {
    droppedInputs.add(inputs.offer(p.name, p, input));
  }

  void auth(Peer p, String name, String password, boolean create) {
    if (p.working || p.name != null) return;
    if (create && (draining || maintenance)) {
      p.send("error", "区服维护中");
      return;
    }
    p.working = true;
    try {
      io.execute(
          () -> {
            boolean valid = false;
            try {
              valid = store.login(name, password, create);
            } catch (Exception e) {
              System.err.println("认证服务异常 " + e.getClass());
            }
            boolean ok = valid;
            lobby.execute(
                () -> {
                  if (!p.channel.isActive()) return;
                  if (!ok) {
                    p.working = false;
                    p.send("error", "账号或密码错误，或该账号已注册");
                    return;
                  }
                  if ((maintenance || draining) && !routes.containsKey(name)) {
                    p.working = false;
                    p.send("error", "区服维护中");
                    return;
                  }
                  if (online.size() >= maxOnline && !online.containsKey(name) && !routes.containsKey(name)) {
                    p.working = false;
                    p.send("error", "区服人数已满");
                    return;
                  }
                  p.name = name;
                  Peer old = online.put(name, p);
                  if (old != null) {
                    old.inputs = null;
                    old.send("kick", "账号在其他窗口登录");
                    old.channel.close();
                  }
                  users = online.size();
                  Room room = routes.get(name);
                  p.send("welcome", Map.of("name", name, "returning", room != null));
                  if (room != null) room.shard.loop.execute(() -> room.join(p));
                  else if (waiting.containsKey(name)) p.send("waiting", waiting.size());
                  p.working = false;
                });
          });
    } catch (RejectedExecutionException e) {
      p.working = false;
      p.send("error", "认证繁忙");
    }
  }

  void disconnect(Peer p) {
    p.inputs = null;
    lobby.execute(
        () -> {
          if (p.name == null || !online.remove(p.name, p)) return;
          users = online.size();
          waiting.remove(p.name);
          Room room = routes.get(p.name);
          if (room != null)
            room.shard.loop.execute(
                () -> {
                  if (room.peers.remove(p.name, p)) {
                    inBattle.decrementAndGet();
                    room.inputs.detach(p.name, p);
                    room.game.reset(p.name);
                  }
                });
        });
  }

  void command(Peer p, String op) {
    lobby.execute(
        () -> {
          if (p.name == null || online.get(p.name) != p) return;
          if (op.equals("stats")) {
            if (p.working) return;
            p.working = true;
            try {
              io.execute(
                  () -> {
                    try {
                      p.send(
                          "stats",
                          Map.of("leaders", store.leaders(), "history", store.history(p.name)));
                    } catch (Exception e) {
                      p.send("error", "读取战绩失败");
                    } finally {
                      p.working = false;
                    }
                  });
            } catch (RejectedExecutionException e) {
              p.working = false;
              p.send("error", "查询繁忙");
            }
            return;
          }
          if (routes.containsKey(p.name)) return;
          switch (op) {
            case "match" -> {
              if (maintenance || !ready()) {
                p.send("error", "区服暂不接受新对局");
                return;
              }
              waiting.putIfAbsent(p.name, System.nanoTime());
              p.send("waiting", waiting.size());
            }
            case "cancel" -> {
              waiting.remove(p.name);
              p.send("lobby", true);
            }
          }
        });
  }

  // 大厅串行拥有等待队列和路由。人数不足时以机器人填满空位。
  private void match() {
    if (maintenance || !ready() || outstanding.get() >= 256) return;
    for (int i = 0; i < batch && rooms < maxRooms && !waiting.isEmpty(); i++) {
      if (waiting.size() < 10
          && NANOSECONDS.toMillis(System.nanoTime() - waiting.firstEntry().getValue()) < waitMs)
        break;
      startRoom();
    }
    queued = waiting.size();
  }

  // assigned 只在大厅线程读写，包含已经分派但尚未进入分片 active 的房间。
  private Shard selectShard() {
    Shard best = shards[Math.floorMod(cursor++, shards.length)];
    for (Shard candidate : shards)
      if (candidate.assigned < best.assigned) best = candidate;
    best.assigned++;
    return best;
  }

  private void startRoom() {
    List<Peer> peers = new ArrayList<>();
    while (!waiting.isEmpty() && peers.size() < 10)
      peers.add(online.get(waiting.pollFirstEntry().getKey()));
    Shard shard = selectShard();
    Room r = new Room(shard, peers);
    for (Peer p : peers) routes.put(p.name, r);
    rooms++;
    shard.loop.execute(
        () -> {
          shard.active.add(r);
          peers.forEach(r::attach);
          r.broadcast();
        });
  }

  private final class Shard {
    final ScheduledExecutorService loop;
    int assigned;
    final List<Room> active = new ArrayList<>();

    Shard(int i) {
      loop =
          Executors.newSingleThreadScheduledExecutor(
              Thread.ofPlatform().name("battle-" + i).factory());
      loop.scheduleAtFixedRate(
          () -> {
            if (active.isEmpty()) return;
            rounds.increment();
            long start = System.nanoTime();
            for (var it = active.iterator(); it.hasNext(); ) {
              Room r = it.next();
              try {
                r.step();
                frames.increment();
                if (r.game.over()) {
                  it.remove();
                  finish(r, r.game.results());
                }
              } catch (RuntimeException e) {
                it.remove();
                e.printStackTrace();
                finish(r, List.of());
              }
            }
            long ns = System.nanoTime() - start;
            maxMicros.accumulateAndGet(ns / 1000, Math::max);
            if (ns > 1_000_000_000L / Battle.HZ) slow.increment();
          },
          i * (1_000_000_000L / Battle.HZ) / shards.length,
          1_000_000_000L / Battle.HZ,
          NANOSECONDS);
    }
  }

  private final class Room {
    final Shard shard;
    final Battle game;
    final RoomInputs<Peer> inputs = new RoomInputs<>();
    final Map<String, Peer> peers = new HashMap<>();
    final List<String> humans;
    Battle.Frame previous;
    boolean finished;

    Room(Shard shard, List<Peer> initial) {
      this.shard = shard;
      humans = initial.stream().map(p -> p.name).toList();
      var names = new ArrayList<>(humans);
      while (names.size() < 10) names.add("@BOT" + names.size());
      game = new Battle(UUID.randomUUID().toString(), names, seconds);
    }

    void join(Peer p) {
      if (finished || game.over()) return;
      attach(p);
      broadcast();
    }

    void attach(Peer p) {
      game.reset(p.name);
      if (peers.put(p.name, p) == null) inBattle.incrementAndGet();
      inputs.attach(p.name, p);
      p.inputs = inputs;
      p.send(
          "start",
          Map.of(
              "id",
              game.id,
              "walls",
              Battle.WALLS,
              "hz",
              Battle.HZ,
              "width",
              Battle.W,
              "height",
              Battle.H));
      previous = null;
    }

    void step() {
      inputs.drain(game);
      game.step();
      if (game.over() || previous == null || game.frameTick() % 2 == 0) broadcast();
    }

    void broadcast() {
      if (peers.isEmpty()) return;
      Battle.Frame now = game.frame();
      byte[] compact = null, json = null;
      ByteBuf shared = null;
      long total = 0;
      try {
        for (Peer p : peers.values()) {
          if (!p.binary) {
            if (json == null) json = legacy(now);
            p.raw(json);
            total += json.length;
            continue;
          }
          if (!p.channel.isActive()) continue;
          if (!p.channel.isWritable()) {
            p.channel.close();
            continue;
          }
          if (compact == null) compact = Snapshot.encode(now);
          if (p.web) p.write(compact, true);
          else {
            // 同房间共用一份带 TCP 头的不可变数据，每条连接独立推进 readerIndex。
            if (shared == null) shared = Wire.encode(p.channel, compact, Snapshot.TYPE);
            p.channel.writeAndFlush(shared.retainedDuplicate());
          }
          total += compact.length;
        }
      } finally {
        if (shared != null) shared.release();
      }
      sentBytes.add(total);
      previous = now;
    }

    byte[] legacy(Battle.Frame now) {
      String message;
      if (previous == null || now.tick() % 30 == 0) message = packet("frame", now);
      else {
        var changed = new ArrayList<Battle.View>();
        for (int i = 0; i < now.players().size(); i++) {
          var v = now.players().get(i);
          if (!v.equals(previous.players().get(i))) changed.add(v);
        }
        message =
            packet(
                "delta",
                Map.of(
                    "base",
                    previous.tick(),
                    "tick",
                    now.tick(),
                    "left",
                    now.left(),
                    "blue",
                    now.blue(),
                    "red",
                    now.red(),
                    "players",
                    changed,
                    "shots",
                    now.shots()));
      }
      return message.getBytes(UTF_8);
    }
  }

  private void finish(Room room, List<Battle.Result> rows) {
    // 当前仍在房间所属分片。清空后，延迟到达的旧连接断开事件不会重复扣减。
    room.finished = true;
    inBattle.addAndGet(-room.peers.size());
    room.peers.clear();
    // 返回大厅后再进行异步事务。不可将可变 Battle 交给 JDBC 线程。
    lobby.execute(
        () -> {
          rooms--;
          room.shard.assigned--;
          for (String n : room.humans) {
            routes.remove(n, room);
            Peer p = online.get(n);
            if (p != null) {
              p.inputs = null;
              p.send("end", rows);
            }
          }
          if (!rows.isEmpty()) {
            outstanding.incrementAndGet();
            writer.execute(() -> {
              try {
                for (int attempt = 0; attempt < 3; attempt++) {
                  try {
                    store.stage(zone, rows);
                    credit(rows);
                    return;
                  } catch (Exception e) {
                    System.err.println("结算重试 " + rows.getFirst().match() + " " + e.getClass());
                  }
                }
                failed.increment();
              } finally {
                outstanding.decrementAndGet();
              }
            });
          }
        });
  }

  private void credit(List<Battle.Result> rows) throws java.sql.SQLException {
    store.complete(zone, rows);
    if (!lobby.isShutdown())
      lobby.execute(() -> rows.forEach(row -> {
        Peer p = online.get(row.name());
        if (p != null) p.send("saved", row.match());
      }));
  }

  private void recover() {
    try {
      for (var rows : store.pending(zone)) {
        try {
          credit(rows);
        } catch (Exception e) {
          failed.increment();
          System.err.println("待重试的结算 " + rows.getFirst().match());
        }
      }
    } catch (Exception e) {
      System.err.println("无法读取结算队列 " + e.getClass());
    }
  }

  public void close() {
    health.shutdownNow();
    for (Shard shard : shards) shard.loop.shutdownNow();
    io.shutdownNow();
    lobby.shutdownNow();
    writer.shutdown();
    try {
      writer.awaitTermination(10, SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
