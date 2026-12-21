package arena;

import static java.lang.Math.*;

import java.util.*;

/** 时间统一用逻辑帧。每个实例仅由分配给该房间的逻辑线程访问。 */
public final class Battle {
  public static final int HZ = 30, W = 1200, H = 720, R = 15, MAG = 12;

  public record Wall(int x, int y, int w, int h) {
    boolean hits(double px, double py, int radius) {
      double dx = px - clamp(px, x, x + w), dy = py - clamp(py, y, y + h);
      return dx * dx + dy * dy <= radius * radius;
    }
  }

  public static final List<Wall> WALLS =
      List.of(
          new Wall(225, 125, 55, 150),
          new Wall(225, 445, 55, 150),
          new Wall(920, 125, 55, 150),
          new Wall(920, 445, 55, 150),
          new Wall(440, 190, 130, 42),
          new Wall(630, 488, 130, 42),
          new Wall(555, 314, 90, 92),
          new Wall(535, 55, 130, 32),
          new Wall(535, 633, 130, 32));

  public record Input(int seq, double dx, double dy, double angle, boolean fire, boolean reload) {
    public Input {
      if (seq < 1
          || !Double.isFinite(dx + dy + angle)
          || abs(dx) > 1
          || abs(dy) > 1
          || abs(angle) > 100) throw new IllegalArgumentException("输入越界");
    }
  }

  public record View(
      String name,
      int team,
      int x,
      int y,
      int hp,
      int ammo,
      double angle,
      int kills,
      int deaths,
      int respawn,
      int reload,
      int ack) {}

  public record Shot(int id, int x, int y, int team) {}

  public record Frame(
      int tick, int left, int blue, int red, List<View> players, List<Shot> shots) {}

  public record Result(String match, String name, int kills, int deaths, int points) {}

  static final class Player {
    final String name;
    final int team, slot;
    double x, y, angle;
    int hp, ammo, kills, deaths, respawn, reload, cooldown, last, ack;
    Input input;
    boolean trigger, manual;

    Player(String name, int index) {
      this.name = name;
      team = index % 2;
      slot = index / 2;
      spawn();
    }

    void spawn() {
      x = team == 0 ? 80 : W - 80;
      y = 100 + slot * 130;
      hp = 100;
      ammo = MAG;
      angle = team * PI;
      reload = cooldown = 0;
      stop();
    }

    void stop() {
      input = null;
      trigger = manual = false;
    }

    View view() {
      return new View(
          name,
          team,
          (int) x,
          (int) y,
          hp,
          ammo,
          round(angle * 1000) / 1000d,
          kills,
          deaths,
          respawn,
          reload,
          ack);
    }
  }

  private static final class Bullet {
    final Player owner;
    final int id;
    double x, y, dx, dy;

    Bullet(Player p, int id) {
      this.id = id;
      owner = p;
      x = p.x;
      y = p.y;
      dx = cos(p.angle) * 6;
      dy = sin(p.angle) * 6;
    }
  }

  final Map<String, Player> players = new LinkedHashMap<>();
  private final List<Bullet> bullets = new ArrayList<>();
  private final int[] score = new int[2];
  private int tick, serial;
  private final int limit;
  public final String id;

  public Battle(String id, List<String> names, int seconds) {
    this.id = id;
    limit = seconds * HZ;
    if (names.size() > 10 || names.size() < 2 || seconds < 1) throw new IllegalArgumentException();
    for (String n : names)
      if (players.put(n, new Player(n, players.size())) != null)
        throw new IllegalArgumentException();
  }

  public int frameTick() {
    return tick;
  }

  public boolean over() {
    return tick >= limit;
  }

  public void reset(String name) {
    Player p = players.get(name);
    p.stop();
    p.ack = 0;
  }

  // 输入是按键状态，不是位移量。重复发包不会让角色一帧移动多次。
  public void accept(String name, Input in) {
    Player p = players.get(name);
    if (p == null || p.hp == 0 || p.ack >= in.seq) return;
    p.ack = in.seq;
    p.input = in;
    p.last = tick;
    p.trigger |= in.fire;
    p.manual |= in.reload;
  }

  private boolean blocked(double x, double y, int r) {
    if (x < r || x > W - r || y < r || y > H - r) return true;
    for (Wall wall : WALLS) if (wall.hits(x, y, r)) return true;
    return false;
  }

  private void bot(Player p) {
    Player target = null;
    double nearest = Double.MAX_VALUE;
    for (Player q : players.values())
      if (q.team != p.team && q.hp > 0) {
        double d = hypot(q.x - p.x, q.y - p.y);
        if (d < nearest) {
          nearest = d;
          target = q;
        }
      }
    if (target == null) {
      p.stop();
      return;
    }
    double a = atan2(target.y - p.y, target.x - p.x);
    double wave = sin(tick * .043 + p.slot * 2);
    accept(
        p.name,
        new Input(
            tick,
            nearest > 260 ? cos(a) * .68 : 0,
            wave * .85,
            a + wave * .1,
            tick % 90 < 59,
            false));
  }

  private void advance(Player p) {
    if (p.hp == 0) {
      if (--p.respawn == 0) p.spawn();
      return;
    }
    if (p.name.startsWith("@")) bot(p);
    if (p.cooldown > 0) p.cooldown--;
    if (p.reload > 0 && --p.reload == 0) p.ammo = MAG;
    if (tick - p.last > 10) p.stop();
    Input in = p.input;
    if (in == null) return;
    double step = 7 / max(1, hypot(in.dx, in.dy));
    double x = p.x + step * in.dx, y = p.y + step * in.dy;
    if (!blocked(x, p.y, R)) p.x = x;
    if (!blocked(p.x, y, R)) p.y = y;
    p.angle = in.angle;
    if (p.manual && p.ammo < MAG && p.reload == 0) p.reload = 36;
    if ((in.fire || p.trigger) && p.reload == 0 && p.cooldown == 0) {
      bullets.add(new Bullet(p, ++serial));
      p.cooldown = 6;
      if (--p.ammo == 0) p.reload = 36;
    }
    p.trigger = p.manual = false;
  }

  private boolean hit(Bullet b) {
    // 拆成 4 个小步检测，避免高速子弹一步跨过薄障碍。
    for (int i = 0; i < 4; i++) {
      b.x += b.dx;
      b.y += b.dy;
      if (blocked(b.x, b.y, 3)) return true;
      for (Player p : players.values()) {
        if (p.team == b.owner.team || p.hp == 0 || hypot(p.x - b.x, p.y - b.y) > R + 3) continue;
        p.hp -= 25;
        if (p.hp == 0) {
          p.stop();
          p.deaths++;
          p.respawn = 5 * HZ;
          b.owner.kills++;
          score[b.owner.team]++;
        }
        return true;
      }
    }
    return false;
  }

  public void step() {
    if (over()) return;
    tick++;
    players.values().forEach(this::advance);
    bullets.removeIf(this::hit);
  }

  public Frame frame() {
    return new Frame(
        tick,
        limit - tick,
        score[0],
        score[1],
        players.values().stream().map(Player::view).toList(),
        bullets.stream().map(b -> new Shot(b.id, (int) b.x, (int) b.y, b.owner.team)).toList());
  }

  public List<Result> results() {
    if (!over()) throw new IllegalStateException("对局尚未结束");
    return players.values().stream()
        .filter(p -> !p.name.startsWith("@"))
        .map(
            p ->
                new Result(
                    id,
                    p.name,
                    p.kills,
                    p.deaths,
                    10 + 5 * p.kills + (score[p.team] > score[1 - p.team] ? 20 : 0)))
        .toList();
  }
}
