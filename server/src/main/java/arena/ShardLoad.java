package arena;

import java.util.List;
import java.util.function.DoubleSupplier;

/** 每个分片只由自己的战斗线程计时；大厅每次分房读取一次已发布的均值。 */
final class ShardLoad {
  static final long PERIOD = 1_000_000_000L / Battle.HZ;
  static final double LIMIT = 0.80;
  private long total;
  private int samples;
  private volatile double average;
  int rooms; // 仅大厅读写，包括尚未执行 attach 的房间

  void record(long nanos) {
    total += nanos;
    if (++samples == Battle.HZ) {
      average = (double) total / (PERIOD * Battle.HZ);
      samples = 0;
      total = 0;
    }
  }

  void idle() {
    samples = 0;
    total = 0;
    average = 0;
  }

  double ratio() {
    return average;
  }

  // 返回列表长度表示扩容，-1 表示本次保留队列，下次匹配再检。
  static int select(List<ShardLoad> loads, int max, DoubleSupplier cpu) {
    int best = 0;
    double min = Double.POSITIVE_INFINITY;
    for (int i = 0; i < loads.size(); i++) {
      ShardLoad load = loads.get(i);
      double value = load.rooms == 0 ? 0 : load.ratio();
      if (value < min || (value == min && load.rooms < loads.get(best).rooms)) {
        best = i;
        min = value;
      }
    }
    if (min < LIMIT) return best;
    double usage = cpu.getAsDouble();
    if (loads.size() < max && usage >= 0 && usage < 0.90) return loads.size();
    // 达到上限或 CPU 指标不可用时，仍允许利用剩余帧预算。
    return min >= 1 || usage >= 0.90 ? -1 : best;
  }
}
