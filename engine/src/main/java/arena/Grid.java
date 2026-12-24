package arena;

import java.util.*;

/** 大地图 AOI 实验。格子大小等于视距，九宫格给出候选集，再按半径过滤。 */
public final class Grid {
  public record Point(int id, int x, int y) {}

  private record Cell(int x, int y) {}

  private final int radius;
  private final Map<Cell, List<Point>> cells = new HashMap<>();

  public Grid(int radius, List<Point> players) {
    if (radius <= 0) throw new IllegalArgumentException();
    this.radius = radius;
    for (Point p : players) cells.computeIfAbsent(cell(p), k -> new ArrayList<>()).add(p);
  }

  private Cell cell(Point p) {
    return new Cell(Math.floorDiv(p.x, radius), Math.floorDiv(p.y, radius));
  }

  public List<Integer> visible(Point p) {
    var c = cell(p);
    List<Integer> ids = new ArrayList<>();
    for (int i = -1; i <= 1; i++)
      for (int j = -1; j <= 1; j++) {
        for (Point q : cells.getOrDefault(new Cell(c.x + i, c.y + j), List.of())) {
          double x = (double) q.x - p.x, y = (double) q.y - p.y;
          if (q.id != p.id && x * x + y * y <= (double) radius * radius) ids.add(q.id);
        }
      }
    return ids;
  }
}
