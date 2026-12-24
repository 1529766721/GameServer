package arena;

import com.zaxxer.hikari.*;
import java.security.*;
import java.sql.*;
import java.util.*;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import redis.clients.jedis.JedisPooled;

/** 只在存储工作线程上调用阻塞接口。数据库是积分真值，Redis 只是可重建的前十名。 */
final class Store implements AutoCloseable {
  record Rank(String name, long points) {}

  record History(String match, int kills, int deaths, int points) {}

  private final HikariDataSource pool;
  private final JedisPooled cache;
  private static final String KEY = "arena:leaders";
  private volatile boolean ready;

  Store(String url, String user, String pass, String redis) throws SQLException {
    HikariConfig c = new HikariConfig();
    c.setJdbcUrl(url);
    c.setUsername(user);
    c.setPassword(pass);
    c.setMaximumPoolSize(Integer.parseInt(Application.env("DB_POOL", "6")));
    c.setMinimumIdle(1);
    c.setConnectionTimeout(5000);
    c.setValidationTimeout(2000);
    pool = new HikariDataSource(c);
    cache = redis.isBlank() ? null : new JedisPooled(redis, 6379);
    try (Connection db = pool.getConnection();
        Statement s = db.createStatement()) {
      s.execute(
          "CREATE TABLE IF NOT EXISTS accounts(name VARCHAR(20) PRIMARY KEY, salt VARBINARY(16),"
              + " digest VARBINARY(32), points BIGINT NOT NULL DEFAULT 0)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS battles(id BIGINT AUTO_INCREMENT PRIMARY KEY, game_id"
              + " VARCHAR(36), name VARCHAR(20), kills INT, deaths INT, points INT,"
              + " UNIQUE(game_id,name))");
      s.execute("CREATE TABLE IF NOT EXISTS pending_games("
          + "zone_id VARCHAR(96) NOT NULL, game_id VARCHAR(36) NOT NULL, payload TEXT NOT NULL,"
          + " PRIMARY KEY(zone_id,game_id))");
      s.execute("CREATE TABLE IF NOT EXISTS settlements(game_id VARCHAR(36) PRIMARY KEY)");
    }
    refresh();
  }

  boolean available() {
    try (var db = pool.getConnection()) {
      return db.isValid(2);
    } catch (SQLException e) {
      return false;
    }
  }

  private byte[] hash(String secret, byte[] salt) throws GeneralSecurityException {
    return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        .generateSecret(new PBEKeySpec(secret.toCharArray(), salt, 600000, 256))
        .getEncoded();
  }

  boolean login(String name, String secret, boolean register) throws Exception {
    if (!name.matches("[a-z0-9_]{3,16}") || secret.length() < 8 || secret.length() > 80)
      return false;
    if (register) {
      byte[] salt = new byte[16];
      new SecureRandom().nextBytes(salt);
      byte[] digest = hash(secret, salt);
      try (Connection db = pool.getConnection();
          var s = db.prepareStatement("INSERT INTO accounts(name,salt,digest) VALUES(?,?,?)")) {
        s.setString(1, name);
        s.setBytes(2, salt);
        s.setBytes(3, digest);
        s.executeUpdate();
        return true;
      } catch (SQLIntegrityConstraintViolationException duplicate) {
        return false;
      }
    }
    byte[] salt, digest;
    try (Connection db = pool.getConnection();
        var s = db.prepareStatement("SELECT salt,digest FROM accounts WHERE name=?")) {
      s.setString(1, name);
      try (var r = s.executeQuery()) {
        if (!r.next()) return false;
        salt = r.getBytes(1);
        digest = r.getBytes(2);
      }
    }
    return MessageDigest.isEqual(hash(secret, salt), digest);
  }

  // 持久化后即使进程退出，使用相同 ZONE_ID 的实例仍可继续入账。
  void stage(String zone, List<Battle.Result> rows) throws SQLException {
    try (var db = pool.getConnection();
         var s = db.prepareStatement("INSERT INTO pending_games(zone_id,game_id,payload) VALUES(?,?,?)")) {
      s.setString(1, zone);
      s.setString(2, rows.getFirst().match());
      s.setString(3, Arena.JSON.toJson(rows));
      s.executeUpdate();
    } catch (SQLIntegrityConstraintViolationException duplicate) {
      // 上一次 INSERT 已提交但返回值可能丢失。
    }
  }

  List<List<Battle.Result>> pending(String zone) throws SQLException {
    var result = new ArrayList<List<Battle.Result>>();
    try (var db = pool.getConnection();
         var s = db.prepareStatement("SELECT payload FROM pending_games WHERE zone_id=? LIMIT 128")) {
      s.setString(1, zone);
      try (var r = s.executeQuery()) {
        while (r.next())
          result.add(List.of(Arena.JSON.fromJson(r.getString(1), Battle.Result[].class)));
      }
    }
    return result;
  }

  void complete(String zone, List<Battle.Result> rows) throws SQLException {
    settle(rows);
    // 提交与清除之间崩溃会重放，settlements 主键保护积分。
    try (var db = pool.getConnection();
         var s = db.prepareStatement("DELETE FROM pending_games WHERE zone_id=? AND game_id=?")) {
      s.setString(1, zone);
      s.setString(2, rows.getFirst().match());
      s.executeUpdate();
    }
  }

  // 整局事务。只有占到 game_id 的事务可以发奖，重复请求在第一步结束。
  boolean settle(List<Battle.Result> rows) throws SQLException {
    if (rows.isEmpty()) return false;
    try (Connection db = pool.getConnection()) {
      db.setAutoCommit(false);
      try (var once = db.prepareStatement("INSERT INTO settlements(game_id) VALUES(?)");
          var add = db.prepareStatement("UPDATE accounts SET points=points+? WHERE name=?");
          var log =
              db.prepareStatement(
                  "INSERT INTO battles(game_id,name,kills,deaths,points) VALUES(?,?,?,?,?)")) {
        once.setString(1, rows.getFirst().match());
        try {
          once.executeUpdate();
        } catch (SQLIntegrityConstraintViolationException duplicate) {
          db.rollback();
          return false;
        }
        for (var row : rows) {
          add.setInt(1, row.points());
          add.setString(2, row.name());
          if (add.executeUpdate() != 1) throw new SQLException("找不到参赛账号");
          log.setString(1, row.match());
          log.setString(2, row.name());
          log.setInt(3, row.kills());
          log.setInt(4, row.deaths());
          log.setInt(5, row.points());
          log.executeUpdate();
        }
        db.commit();
      } catch (SQLException ex) {
        db.rollback();
        throw ex;
      }
    }
    refresh();
    return true;
  }

  List<History> history(String name) throws SQLException {
    List<History> rows = new ArrayList<>();
    try (Connection db = pool.getConnection();
        var s =
            db.prepareStatement(
                "SELECT game_id,kills,deaths,points FROM battles WHERE name=? ORDER BY id DESC"
                    + " LIMIT 5")) {
      s.setString(1, name);
      try (var r = s.executeQuery()) {
        while (r.next())
          rows.add(new History(r.getString(1), r.getInt(2), r.getInt(3), r.getInt(4)));
      }
    }
    return rows;
  }

  private List<Rank> top() throws SQLException {
    List<Rank> ranks = new ArrayList<>();
    try (Connection db = pool.getConnection();
        var s = db.createStatement();
        var r =
            s.executeQuery(
                "SELECT name,points FROM accounts WHERE points>0 ORDER BY points DESC,name DESC"
                    + " LIMIT 10")) {
      while (r.next()) ranks.add(new Rank(r.getString(1), r.getLong(2)));
    }
    return ranks;
  }

  private synchronized void refresh() {
    if (cache == null) return;
    ready = false;
    try {
      var ranks = top();
      cache.del(KEY);
      for (var r : ranks) cache.zadd(KEY, r.points, r.name);
      ready = true;
    } catch (Exception e) {
      System.err.println("榜单缓存暂不可用，采用 SQL 查询");
    }
  }

  List<Rank> leaders() throws SQLException {
    if (ready)
      try {
        var rows = cache.zrevrangeWithScores(KEY, 0, 9);
        if (!rows.isEmpty() && ready)
          return rows.stream().map(t -> new Rank(t.getElement(), (long) t.getScore())).toList();
      } catch (Exception e) {
        ready = false;
      }
    return top();
  }

  public void close() {
    if (cache != null) cache.close();
    pool.close();
  }
}
