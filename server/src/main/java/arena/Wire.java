package arena;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.protobuf.*;
import io.netty.buffer.*;
import io.netty.channel.Channel;
import java.io.*;

/** 对应 docs/arena.proto。TCP 先按长度拆帧，Protobuf 只处理完整的包体。 */
final class Wire {
  static final int MAGIC = 0x4152, HEADER = 16;

  record Request(
      String op,
      String name,
      String password,
      int seq,
      double dx,
      double dy,
      double angle,
      boolean fire,
      boolean reload,
      boolean binary) {
    Request(String op, String name, String password, int seq, double dx, double dy,
            double angle, boolean fire, boolean reload) {
      this(op, name, password, seq, dx, dy, angle, fire, reload, false);
    }
  }

  static byte[] body(Request r) throws IOException {
    var out = new ByteArrayOutputStream();
    var c = CodedOutputStream.newInstance(out);
    c.writeString(1, r.op);
    if (r.name != null) c.writeString(2, r.name);
    if (r.password != null) c.writeString(3, r.password);
    if (r.op.equals("input")) {
      c.writeDouble(4, r.dx);
      c.writeDouble(5, r.dy);
      c.writeDouble(6, r.angle);
      c.writeBool(7, r.fire);
      c.writeBool(8, r.reload);
    }
    if (r.binary) c.writeBool(9, true);
    c.flush();
    return out.toByteArray();
  }

  static int type(String op) {
    return switch (op) {
      case "login" -> 1001;
      case "register" -> 1002;
      case "ping" -> 1003;
      case "match" -> 2001;
      case "cancel" -> 2002;
      case "stats" -> 2003;
      case "input" -> 3001;
      default -> throw new IllegalArgumentException();
    };
  }

  static Request decode(ByteBuf b) throws IOException {
    if (b.readUnsignedShort() != MAGIC || b.readUnsignedByte() != 1 || b.readByte() != 0)
      throw new IOException();
    int id = b.readInt(), seq = b.readInt(), len = b.readInt();
    if (len != b.readableBytes()) throw new IOException();
    var c = CodedInputStream.newInstance(b.nioBuffer());
    String op = "", name = "", pw = "";
    double dx = 0, dy = 0, a = 0;
    boolean fire = false, reload = false, binary = false;
    while (!c.isAtEnd()) {
      int tag = c.readTag();
      switch (tag) {
        case 10 -> op = c.readStringRequireUtf8();
        case 18 -> name = c.readStringRequireUtf8();
        case 26 -> pw = c.readStringRequireUtf8();
        case 33 -> dx = c.readDouble();
        case 41 -> dy = c.readDouble();
        case 49 -> a = c.readDouble();
        case 56 -> fire = c.readBool();
        case 64 -> reload = c.readBool();
        case 72 -> binary = c.readBool();
        default -> {
          if (!c.skipField(tag)) throw new IOException();
        }
      }
    }
    if (type(op) != id) throw new IOException();
    return new Request(op, name, pw, seq, dx, dy, a, fire, reload, binary);
  }

  static ByteBuf request(Channel channel, Request r) throws IOException {
    byte[] data = body(r);
    return channel.alloc().buffer(HEADER + data.length)
        .writeShort(MAGIC).writeByte(1).writeByte(0).writeInt(type(r.op()))
        .writeInt(r.seq()).writeInt(data.length).writeBytes(data);
  }

  static ByteBuf encode(Channel channel, String json) {
    return encode(channel, json.getBytes(UTF_8));
  }

  static ByteBuf encode(Channel channel, byte[] data) {
    return encode(channel, data, 4000);
  }

  static ByteBuf encode(Channel channel, byte[] data, int type) {
    return channel
        .alloc()
        .buffer(HEADER + data.length)
        .writeShort(MAGIC)
        .writeByte(1)
        .writeByte(1)
        .writeInt(type)
        .writeInt(0)
        .writeInt(data.length)
        .writeBytes(data);
  }
}
