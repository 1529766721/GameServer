package arena;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class RobotTest {
  @Test
  void levelsMustGrow() {
    assertArrayEquals(new int[] {10, 100, 200}, Robot.levels("10,100,200"));
    for (String invalid : new String[] {"0", "1,1", "4,2", "2,", "-1", "10001"})
      assertThrows(IllegalArgumentException.class, () -> Robot.levels(invalid));
  }

  @Test
  void commonWindowExcludesWarmupAndDetectsSilentClients() {
    var w = new Robot.Window(2, 1);
    long t = w.start;
    w.frame(0, t - 1, t - 100);
    w.frame(0, t, t - 1);
    assertEquals(-1, w.percentile(99));
    w.frame(0, t + 66_000_001, t);
    w.frame(0, t + 166_000_001, t + 66_000_001);
    w.frame(1, w.end, t);
    assertEquals(0, w.minFrames());
    w.frame(1, t + 1, t - 1);
    assertEquals(1, w.minFrames());
    assertEquals(4, w.frames.sum());
    assertEquals(67, w.percentile(50));
    assertEquals(100, w.percentile(99));
  }

  @Test
  void ackMustAdvanceThroughoutWindow() throws Exception {
    var w = new Robot.Window(2, 20);
    long t = w.start, second = 1_000_000_000L;
    w.acknowledge(0, t - 1, 1);
    w.acknowledge(0, t, 50);
    w.acknowledge(0, t + second, 50);
    w.acknowledge(1, t, 1);
    w.acknowledge(1, t + 11 * second, 2);
    assertEquals(0, w.responsive());
    w.acknowledge(0, t + 6 * second, 51);
    assertEquals(0, w.responsive());
    w.acknowledge(0, t + 15 * second, 52);
    assertEquals(1, w.responsive());
    assertThrows(java.io.IOException.class, () -> w.acknowledge(0, t + 16 * second, 51));
  }
}
