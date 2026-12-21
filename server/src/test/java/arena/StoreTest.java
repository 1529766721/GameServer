package arena;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.*;
import org.junit.jupiter.api.Test;

class StoreTest {
  @Test
  void rollbackThenRetryAndDuplicate() throws Exception {
    try (var db = new Store("jdbc:h2:mem:test;MODE=MySQL", "sa", "", "")) {
      assertTrue(db.login("alpha", "abcdefgh", true));
      assertFalse(db.login("alpha", "abcdefgh", true));
      assertFalse(db.login("alpha", "wrongpass", false));
      assertTrue(db.login("alpha", "abcdefgh", false));
      var a = new Battle.Result("battle", "alpha", 3, 1, 45);
      var missing = new Battle.Result("battle", "missing", 0, 0, 10);
      assertThrows(SQLException.class, () -> db.settle(List.of(a, missing)));
      assertTrue(db.history("alpha").isEmpty());
      assertTrue(db.settle(List.of(a)));
      assertFalse(db.settle(List.of(a)));
      assertEquals(45, db.leaders().getFirst().points());
      assertEquals(1, db.history("alpha").size());
    }
  }
}
