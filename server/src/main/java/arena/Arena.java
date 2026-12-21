package arena;

import static arena.Application.*;
import static java.util.concurrent.TimeUnit.*;

import com.google.gson.Gson;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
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
    volatile boolean working;
    long deadline;
    int rate;

    Peer(Channel ch, boolean web) {
      channel = ch;
      this.web = web;
    }

    void send(String type, Object data) {
      raw(packet(type, data));
    }

    void raw(String json) {
      if (!channel.isActive()) return;
      if (!channel.isWritable()) {
        channel.close();
        return;
      }
      channel.writeAndFlush(web ? new TextWebSocketFrame(json) : Wire.encode(channel, json));
    }
  }

  static String packet(String type, Object data) {
    return JSON.toJson(Map.of("type", type, "data", data));
  }

  private final Store store;
  private final ScheduledExecutorService lobby =
      Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("lobby").factory());
  private final ThreadPoolExecutor io =
      new ThreadPoolExecutor(4, 4, 0, SECONDS, new ArrayBlockingQueue<>(256));
  private final ExecutorService writer = Executors.newSingleThreadExecutor();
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
  private int cursor;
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
    Arrays.setAll(shards, Shard::new);
    lobby.scheduleAtFixedRate(this::match, 100, 100, MILLISECONDS);
  }

  Map<String, Object> metrics() {
    return Map.of(
        "online",
        users,
        "rooms",
        rooms,
        "roomTicks",
        frames.sum(),
        "slowShards",
        slow.sum(),
        "maxShardMicros",
        maxMicros.get(),
        "droppedInputs",
        droppedInputs.sum(),
        "failedSettlements",
        failed.sum());
  }

  void enqueue(RoomInputs<Peer> inputs, Peer p, Battle.Input input) {
    droppedInputs.add(inputs.offer(p.name, p, input));
  }

  void auth(Peer p, String name, String password, boolean create) {
    if (p.working || p.name != null) return;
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
    if (waiting.isEmpty()) return;
    if (waiting.size() < 10
        && NANOSECONDS.toMillis(System.nanoTime() - waiting.firstEntry().getValue()) < waitMs)
      return;
    List<Peer> peers = new ArrayList<>();
    while (!waiting.isEmpty() && peers.size() < 10)
      peers.add(online.get(waiting.pollFirstEntry().getKey()));
    Shard shard = shards[Math.floorMod(cursor++, shards.length)];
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
    final List<Room> active = new ArrayList<>();

    Shard(int i) {
      loop =
          Executors.newSingleThreadScheduledExecutor(
              Thread.ofPlatform().name("battle-" + i).factory());
      loop.scheduleAtFixedRate(
          () -> {
            if (active.isEmpty()) return;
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
          0,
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

    Room(Shard shard, List<Peer> initial) {
      this.shard = shard;
      humans = initial.stream().map(p -> p.name).toList();
      var names = new ArrayList<>(humans);
      while (names.size() < 10) names.add("@BOT" + names.size());
      game = new Battle(UUID.randomUUID().toString(), names, seconds);
    }

    void join(Peer p) {
      if (game.over()) return;
      attach(p);
      broadcast();
    }

    void attach(Peer p) {
      game.reset(p.name);
      peers.put(p.name, p);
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
      Battle.Frame now = game.frame();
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
      for (Peer p : peers.values()) p.raw(message);
      previous = now;
    }
  }

  private void finish(Room room, List<Battle.Result> rows) {
    // 返回大厅后再进行异步事务。不可将可变 Battle 交给 JDBC 线程。
    lobby.execute(
        () -> {
          rooms--;
          for (String n : room.humans) {
            routes.remove(n, room);
            Peer p = online.get(n);
            if (p != null) {
              p.inputs = null;
              p.send("end", rows);
            }
          }
          if (!rows.isEmpty())
            writer.execute(
                () -> {
                  for (int i = 0; i < 3; i++)
                    try {
                      store.settle(rows);
                      lobby.execute(
                          () ->
                              room.humans.forEach(
                                  n -> {
                                    Peer p = online.get(n);
                                    if (p != null) p.send("saved", room.game.id);
                                  }));
                      return;
                    } catch (Exception e) {
                      System.err.println("结算失败 " + room.game.id + " " + e.getMessage());
                    }
                  failed.increment();
                });
        });
  }

  public void close() {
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
