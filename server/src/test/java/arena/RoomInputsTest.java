package arena;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class RoomInputsTest {
  final Battle game = new Battle("room", List.of("a", "b"), 60);
  final RoomInputs<Object> inputs = new RoomInputs<>();
  final Object a = new Object(), b = new Object();
  RoomInputsTest() {
    inputs.attach("a", a);
    inputs.attach("b", b);
  }

  private Battle.View player() {
    return game.frame().players().getFirst();
  }

  @Test
  void sameTickUsesLastMovementAndKeepsTap() {
    inputs.offer("a", a, new Battle.Input(1, -1, 0, 0, true, false));
    inputs.offer("b", b, new Battle.Input(1, 0, 0, 0, false, false));
    inputs.offer("a", a, new Battle.Input(2, 1, 0, 0, false, false));
    inputs.drain(game);
    assertEquals(0, game.frameTick());
    game.step();
    assertEquals(87, player().x());
    assertEquals(2, player().ack());
    assertEquals(11, player().ammo());
    assertEquals(1, game.frame().players().getLast().ack());
  }

  @Test
  void ignoresQueuedMessagesFromReplacedAndDisconnectedPeers() {
    inputs.offer("a", a, new Battle.Input(99, 1, 0, 0, true, false));
    inputs.offer("b", b, new Battle.Input(3, 1, 0, 0, true, false));
    inputs.detach("b", b);
    var next = new Object();
    inputs.attach("a", next);
    inputs.detach("a", a);
    assertEquals(0, inputs.offer("a", next, new Battle.Input(1, 0, 0, 0, false, false)));
    assertEquals(1, inputs.offer("a", a, new Battle.Input(100, 1, 0, 0, true, false)));
    inputs.drain(game);
    game.step();
    assertEquals(1, player().ack());
    assertEquals(12, player().ammo());
    assertEquals(0, game.frame().players().getLast().ack());
  }

  @Test
  void tenPlayersHaveIndependentBudgets() {
    var names = IntStream.range(0, 10).mapToObj(i -> "p" + i).toList();
    var battle = new Battle("full", names, 60);
    var room = new RoomInputs<Object>();
    for (var name : names) {
      var peer = new Object();
      room.attach(name, peer);
      int count = name.equals("p0") ? 50 : 10;
      for (int i = 1; i <= count; i++) {
        var input = new Battle.Input(i, 0, 0, 0, false, false);
        assertEquals(i <= 10 ? 0 : 1, room.offer(name, peer, input));
      }
    }
    room.drain(battle);
    battle.step();
    for (var view : battle.frame().players())
      assertEquals(view.name().equals("p0") ? 50 : 10, view.ack());
  }

  @Test
  void concurrentBurstsKeepEachPlayersLatestInput() {
    var names = IntStream.range(0, 10).mapToObj(i -> "p" + i).toList();
    var battle = new Battle("burst", names, 60);
    var room = new RoomInputs<String>();
    for (var name : names) room.attach(name, name);
    try (var workers = Executors.newFixedThreadPool(10)) {
      for (var name : names)
        workers.execute(
            () -> {
              for (int i = 1; i <= 40; i++)
                room.offer(name, name, new Battle.Input(i, 0, 0, 0, false, false));
            });
    }
    room.drain(battle);
    battle.step();
    for (var view : battle.frame().players()) assertEquals(40, view.ack());
  }

  @Test
  void overflowKeepsLatestAimAndTapAndResetsBudget() {
    for (int i = 1; i <= 11; i++)
      inputs.offer("a", a, new Battle.Input(i, 0, 0, i * .1, i == 1, false));
    assertEquals(1, inputs.offer("a", a, new Battle.Input(10, 1, 0, 0, false, true)));
    inputs.drain(game);
    game.step();
    assertEquals(11, player().ack());
    assertEquals(1.1, player().angle(), .001);
    assertEquals(11, player().ammo());
    for (int i = 12; i <= 21; i++)
      assertEquals(0, inputs.offer("a", a, new Battle.Input(i, 0, 0, 0, false, i == 12)));
    inputs.drain(game);
    game.step();
    assertEquals(21, player().ack());
    assertTrue(player().reload() > 0);
  }
}
