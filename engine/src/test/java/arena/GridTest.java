package arena;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class GridTest {
  @Test
  void nineCellsMatchFullScan() {
    var rng = new Random(42);
    List<Grid.Point> points = new ArrayList<>();
    for (int i = 0; i < 200; i++)
      points.add(new Grid.Point(i, rng.nextInt(800) - 400, rng.nextInt(800) - 400));
    var grid = new Grid(80, points);
    for (var p : points) {
      var expected =
          points.stream()
              .filter(q -> q != p && Math.hypot(q.x() - p.x(), q.y() - p.y()) <= 80)
              .map(Grid.Point::id)
              .toList();
      assertEquals(expected, grid.visible(p).stream().sorted().toList());
    }
  }
}
