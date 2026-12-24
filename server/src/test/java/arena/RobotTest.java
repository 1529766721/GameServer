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
}
