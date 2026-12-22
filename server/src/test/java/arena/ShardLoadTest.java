package arena;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class ShardLoadTest {
  private ShardLoad busy(long nanos) {
    var load = new ShardLoad();
    load.rooms = 1;
    for (int i = 0; i < Battle.HZ; i++) load.record(nanos);
    return load;
  }

  @Test
  void choosesCoolestAndBreaksTiesByReservedRooms() {
    var a = busy(30_000_000);
    var b = busy(10_000_000);
    var loads = List.of(a, b);
    assertEquals(1, ShardLoad.select(loads, 4, () -> 0.4));
    a.rooms = 0;
    assertEquals(0, ShardLoad.select(loads, 4, () -> 0.4));
    a.rooms = 2;
    a.idle();
    b.idle();
    assertEquals(1, ShardLoad.select(loads, 4, () -> 0.4));
  }

  @Test
  void growsOnlyAfterFullWindowAndAssignsNextRoomToNewShard() {
    var a = busy(26_666_666);
    var b = busy(27_000_000);
    var loads = List.of(a, b);
    for (int i = 1; i < Battle.HZ; i++) a.record(26_666_667);
    assertEquals(0, ShardLoad.select(loads, 4, () -> 0.5));
    a.record(26_666_667);
    assertEquals(2, ShardLoad.select(loads, 4, () -> 0.5));
    assertEquals(2, ShardLoad.select(List.of(a, b, new ShardLoad()), 4, () -> 0.5));
    a.idle();
    assertEquals(0.0, a.ratio());
  }

  @Test
  void respectsCapAndDefersWhenSaturated() {
    var loads = List.of(busy(27_000_000), busy(30_000_000));
    assertEquals(0, ShardLoad.select(loads, 2, () -> 0.4));
    assertEquals(0, ShardLoad.select(loads, 4, () -> -1));
    assertEquals(-1, ShardLoad.select(loads, 4, () -> 0.90));
    assertEquals(-1, ShardLoad.select(List.of(busy(35_000_000)), 1, () -> 0.5));
  }
}
