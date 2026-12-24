package arena;

import static java.nio.charset.StandardCharsets.UTF_8;
import com.google.gson.*;
import java.io.*;

final class TestWire {
  static void send(DataOutputStream out, Wire.Request r) throws IOException {
    var body = Wire.body(r);
    out.writeShort(Wire.MAGIC);
    out.writeByte(1);
    out.writeByte(0);
    out.writeInt(Wire.type(r.op()));
    out.writeInt(r.seq());
    out.writeInt(body.length);
    out.write(body);
    out.flush();
  }

  record Message(JsonObject json, Battle.Frame frame) {
    String type() { return frame == null ? json.get("type").getAsString() : "frame"; }
  }

  static JsonObject read(DataInputStream in) throws IOException {
    Message message = receive(in);
    if (message.frame() != null) throw new IOException("需要 JSON 控制包");
    return message.json();
  }

  static Message receive(DataInputStream in) throws IOException {
    if (in.readUnsignedShort() != Wire.MAGIC
        || in.readUnsignedByte() != 1
        || in.readByte() != 1) throw new IOException("响应头错误");
    int type = in.readInt();
    in.readInt();
    int len = in.readInt();
    if (len < 0 || len > 65536) throw new IOException();
    var data = in.readNBytes(len);
    if (data.length != len) throw new EOFException();
    if (type == Snapshot.TYPE) return new Message(null, Snapshot.decode(data));
    if (type != 4000) throw new IOException("响应类型未知");
    return new Message(JsonParser.parseString(new String(data, UTF_8)).getAsJsonObject(), null);
  }
}
