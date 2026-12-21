package arena;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RoomInputsTest {
  final Battle game = new Battle("room", List.of("a", "b"), 60);
  final RoomInputs<Object> inputs = new RoomInputs<>();
  final Object a = new Object(), b = new Object();
  final Map<String, Object> peers = Map.of("a", a, "b", b);

  private Battle.View player() {
    return game.frame().players().getFirst();
  }

  @Test
  void sameTickUsesLastMovementAndKeepsTap() {
    inputs.offer("a", a, new Battle.Input(1, -1, 0, 0, true, false));
    inputs.offer("b", b, new Battle.Input(1, 0, 0, 0, false, false));
    inputs.offer("a", a, new Battle.Input(2, 1, 0, 0, false, false));
    inputs.drain(peers, game);
    assertEquals(0, game.frameTick());
    game.step();
    assertEquals(87, player().x());
    assertEquals(2, player().ack());
    assertEquals(11, player().ammo());
    assertEquals(1, game.frame().players().getLast().ack());
  }

  @Test
  void ignoresQueuedMessagesFromReplacedAndDisconnectedPeers() {
    inputs.offer("a", new Object(), new Battle.Input(99, 1, 0, 0, true, false));
    inputs.offer("b", b, new Battle.Input(3, 1, 0, 0, true, false));
    inputs.offer("a", a, new Battle.Input(1, 0, 0, 0, false, false));
    inputs.drain(Map.of("a", a), game);
    game.step();
    assertEquals(1, player().ack());
    assertEquals(12, player().ammo());
    assertEquals(0, game.frame().players().getLast().ack());
  }

  @Test
  void boundsQueueAndProcessesBacklogInFifoBatches() {
    for (int i = 1; i <= RoomInputs.CAPACITY; i++) {
      assertTrue(inputs.offer("a", a, new Battle.Input(i, 0, 0, 0, false, false)));
    }
    var next = new Battle.Input(RoomInputs.CAPACITY + 1, 0, 0, 0, true, false);
    assertFalse(inputs.offer("a", a, next));
    inputs.drain(peers, game);
    assertEquals(RoomInputs.PER_TICK, player().ack());
    assertTrue(inputs.offer("a", a, next));
    for (int i = RoomInputs.PER_TICK; i < RoomInputs.CAPACITY; i += RoomInputs.PER_TICK)
      inputs.drain(peers, game);
    assertEquals(RoomInputs.CAPACITY, player().ack());
    inputs.drain(peers, game);
    assertEquals(next.seq(), player().ack());
  }
}
