package arena;

import java.util.*;
import java.util.stream.IntStream;
import java.util.function.ToIntFunction;

/** 离线战斗回放基准。没有网络、JDBC、序列化或定时器，不能作为在线人数。 */
public final class BattleScale {
  private record Room(Battle game, List<String> names) {
    static Room create(int i) {
      var names = IntStream.range(0, 10).mapToObj(j -> "p" + (10 * i + j)).toList();
      return new Room(new Battle("r" + i, names, 3600), names);
    }

    int step(int tick, ToIntFunction<Battle.Frame> codec) {
      int index = 0;
      for (String name : names) {
        double angle = (tick + index++ * 10) * .04;
        game.accept(name, new Battle.Input(tick, Math.cos(angle), Math.sin(angle), angle % 6.28, true, false));
      }
      game.step();
      if (tick % 2 != 0) return 0;
      var frame = game.frame();
      if (frame.players().size() != 10) throw new AssertionError();
      return codec.applyAsInt(frame);
    }
  }

  public static void main(String[] args) {
    run(args, frame -> 0);
  }

  public static void run(String[] args, ToIntFunction<Battle.Frame> codec) {
    int rooms = args.length > 0 ? Integer.parseInt(args[0]) : 10000;
    int ticks = args.length > 1 ? Integer.parseInt(args[1]) : 300;
    if (rooms < 1 || rooms > 10000 || ticks < 2 || ticks > 108000)
      throw new IllegalArgumentException();
    var games = IntStream.range(0, rooms).mapToObj(Room::create).toList();
    long start = System.nanoTime(), bytes = 0;
    for (int tick = 1; tick <= ticks; tick++) {
      int seq = tick;
      bytes += games.parallelStream().mapToLong(r -> r.step(seq, codec)).sum();
    }
    double elapsed = (System.nanoTime() - start) / 1e9;
    long views = 10L * rooms * (ticks / 2);
    if (games.stream().anyMatch(r -> r.game.frameTick() != ticks)) throw new AssertionError();
    if (bytes > 0)
      System.out.printf(Locale.ROOT, "snapshotBytes=%d estimatedFanoutBytes=%d%n", bytes, bytes * 10);
    System.out.printf(Locale.ROOT,
        "OFFLINE rooms=%d players=%d ticks=%d inputs=%d playerViews=%d elapsedSeconds=%.3f simulatedSeconds=%.3f%n",
        rooms, 10 * rooms, ticks, 10L * rooms * ticks, views, elapsed, ticks / (double) Battle.HZ);
  }
}
