package arena;

import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;

/** 多个 EventLoop 投递，一个房间线程消费。S 表示连接身份，不能只靠账号区分重连。 */
final class RoomInputs<S> {
  static final int CAPACITY = 256;
  static final int PER_TICK = 64;

  private record Command<S>(String name, S source, Battle.Input input) {}

  private final ArrayBlockingQueue<Command<S>> queue = new ArrayBlockingQueue<>(CAPACITY);

  boolean offer(String name, S source, Battle.Input input) {
    return queue.offer(new Command<>(name, source, input));
  }

  // 只有分片线程能读取 sessions 或修改 game。过期消息也占用本帧预算。
  void drain(Map<String, S> sessions, Battle game) {
    int budget = Math.min(PER_TICK, queue.size());
    for (int i = 0; i < budget; i++) {
      var cmd = queue.poll();
      if (cmd == null) break;
      if (sessions.get(cmd.name()) == cmd.source()) game.accept(cmd.name(), cmd.input());
    }
  }
}
