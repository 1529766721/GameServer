package arena;

import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;

/** 房间线程管理连接和消费输入，EventLoop 只写自己连接的缓冲区。 */
final class RoomInputs<S> {
  static final int PER_PLAYER = 10;
  private final ConcurrentHashMap<String, Slot<S>> slots = new ConcurrentHashMap<>();

  void attach(String name, S source) {
    // 接管时换掉整个缓冲区，已取得旧引用的网络线程也无法写入新连接。
    slots.put(name, new Slot<>(source));
  }

  void detach(String name, S source) {
    var slot = slots.get(name);
    if (slot != null && slot.source == source) slots.remove(name, slot);
  }

  // 返回本次丢弃的状态数，满时仍接收最新输入。
  int offer(String name, S source, Battle.Input input) {
    var slot = slots.get(name);
    return slot != null && slot.source == source ? slot.offer(input) : 1;
  }

  void drain(Battle game) {
    for (var entry : slots.entrySet()) {
      var input = entry.getValue().take();
      if (input != null) game.accept(entry.getKey(), input);
    }
  }

  private static final class Slot<S> {
    final S source;
    private final ArrayDeque<Battle.Input> pending = new ArrayDeque<>(PER_PLAYER);
    private boolean overflowFire, overflowReload;
    private int lastSeq;

    Slot(S source) {
      this.source = source;
    }

    synchronized int offer(Battle.Input input) {
      if (input.seq() <= lastSeq) return 1;
      lastSeq = input.seq();
      boolean full = pending.size() == PER_PLAYER;
      if (full) {
        // 覆盖旧方向时仍保留短按事件。
        var evicted = pending.removeFirst();
        overflowFire |= evicted.fire();
        overflowReload |= evicted.reload();
      }
      pending.addLast(input);
      return full ? 1 : 0;
    }

    synchronized Battle.Input take() {
      var last = pending.peekLast();
      if (last == null) return null;
      boolean fire = overflowFire, reload = overflowReload;
      overflowFire = overflowReload = false;
      while (!pending.isEmpty()) {
        var input = pending.removeFirst();
        fire |= input.fire();
        reload |= input.reload();
      }
      return new Battle.Input(last.seq(), last.dx(), last.dy(), last.angle(), fire, reload);
    }
  }
}
