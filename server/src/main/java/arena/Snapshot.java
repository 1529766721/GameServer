package arena;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.BufferUnderflowException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 4001: 大端序全量快照。每帧独立，不依赖之前的增量。 */
final class Snapshot {
  static final int TYPE = 4001, VERSION = 1;
  private static final int HEADER = 20, PLAYER = 32, SHOT = 9;

  static byte[] encode(Battle.Frame frame) {
    int size = HEADER + SHOT * frame.shots().size();
    for (var p : frame.players()) size += PLAYER + p.name().length();
    var b = ByteBuffer.allocate(size);
    b.put((byte) VERSION).putInt(frame.tick()).putInt(frame.left())
        .putInt(frame.blue()).putInt(frame.red()).put((byte) frame.players().size())
        .putShort((short) frame.shots().size());
    for (var p : frame.players()) {
      // 登录仅接受 ASCII 账号，内置机器人名为 @BOT 加编号。
      String name = p.name();
      b.put((byte) name.length());
      for (int i = 0; i < name.length(); i++) b.put((byte) name.charAt(i));
      b.put((byte) p.team()).putShort((short) p.x()).putShort((short) p.y())
          .put((byte) p.hp()).put((byte) p.ammo()).putDouble(p.angle())
          .putInt(p.kills()).putInt(p.deaths()).putShort((short) p.respawn())
          .putShort((short) p.reload()).putInt(p.ack());
    }
    for (var s : frame.shots())
      b.putInt(s.id()).putShort((short) s.x()).putShort((short) s.y()).put((byte) s.team());
    return b.array();
  }

  static Battle.Frame decode(byte[] payload) throws IOException {
    var b = ByteBuffer.wrap(payload);
    try {
      if (b.get() != VERSION) throw new IOException("快照版本未知");
      int tick = b.getInt(), left = b.getInt(), blue = b.getInt(), red = b.getInt();
      int count = Byte.toUnsignedInt(b.get()), shots = Short.toUnsignedInt(b.getShort());
      if (count < 2 || count > 10 || count * PLAYER + shots * SHOT > b.remaining())
        throw new IOException("快照长度错误");
      var players = new ArrayList<Battle.View>(count);
      for (int i = 0; i < count; i++) {
        int len = Byte.toUnsignedInt(b.get());
        if (len == 0 || len > 16 || len > b.remaining()) throw new IOException("账号长度错误");
        String name = new String(payload, b.position(), len, StandardCharsets.US_ASCII);
        b.position(b.position() + len);
        players.add(new Battle.View(name, b.get(), b.getShort(), b.getShort(),
            b.get(), b.get(), b.getDouble(), b.getInt(), b.getInt(), b.getShort(), b.getShort(), b.getInt()));
      }
      if (shots * SHOT != b.remaining()) throw new IOException("子弹列表长度错误");
      var bullets = new ArrayList<Battle.Shot>(shots);
      for (int i = 0; i < shots; i++)
        bullets.add(new Battle.Shot(b.getInt(), b.getShort(), b.getShort(), b.get()));
      return new Battle.Frame(tick, left, blue, red, List.copyOf(players), List.copyOf(bullets));
    } catch (BufferUnderflowException ex) {
      throw new IOException("快照截断", ex);
    }
  }
}
