package arena;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class BattleTest {
  final Battle b = new Battle("room", List.of("a", "b"), 60);
  final Battle.Player a = b.players.get("a"), target = b.players.get("b");

  void advance(int n) {
    for (int i = 0; i < n; i++) b.step();
  }

  Battle.Input shoot(int i) {
    return new Battle.Input(i, 0, 0, 0, true, false);
  }

  @Test
  void diagonalAndReplay() {
    b.accept("a", new Battle.Input(2, 1, 1, 0, false, false));
    b.accept("a", new Battle.Input(1, -1, 0, 0, false, false));
    b.step();
    assertEquals(7, Math.hypot(a.x - 80, a.y - 100), 1e-6);
    advance(20);
    double x = a.x;
    b.step();
    assertEquals(x, a.x);
    assertThrows(
        IllegalArgumentException.class, () -> new Battle.Input(3, Double.NaN, 0, 0, false, false));
  }

  @Test
  void obstacleStopsMovementAndBullets() {
    a.x = 207;
    a.y = 170;
    target.x = 300;
    target.y = 170;
    b.accept("a", new Battle.Input(1, 1, 0, 0, true, false));
    advance(15);
    assertEquals(207, a.x);
    assertEquals(100, target.hp);
  }

  @Test
  void killsOnceAndRevives() {
    target.x = 120;
    for (int i = 1; i <= 19; i++) {
      b.accept("a", shoot(i));
      b.step();
    }
    assertEquals(0, target.hp);
    assertEquals(1, b.frame().blue());
    advance(149);
    assertEquals(0, target.hp);
    b.step();
    assertEquals(100, target.hp);
    assertEquals(1, target.deaths);
  }

  @Test
  void cooldownAndReload() {
    b.accept("a", shoot(1));
    advance(6);
    assertEquals(11, a.ammo);
    b.step();
    assertEquals(10, a.ammo);
    b.accept("a", new Battle.Input(2, 0, 0, 0, false, true));
    advance(36);
    assertEquals(10, a.ammo);
    b.step();
    assertEquals(12, a.ammo);
  }

  @Test
  void matchClockAndBotExclusion() {
    var game = new Battle("test", List.of("human", "@bot"), 1);
    for (int i = 0; i < 50; i++) game.step();
    assertEquals(30, game.frameTick());
    assertEquals(1, game.results().size());
  }
}
