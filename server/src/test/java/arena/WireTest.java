package arena;

import static org.junit.jupiter.api.Assertions.*;

import io.netty.buffer.*;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.TooLongFrameException;
import java.io.*;
import org.junit.jupiter.api.Test;

class WireTest {
  @Test
  void splitAndCoalesced() throws Exception {
    var input = new Wire.Request("input", "", "", 7, 1, -1, .4, true, false);
    var bytes = new ByteArrayOutputStream();
    TestWire.send(new DataOutputStream(bytes), input);
    TestWire.send(new DataOutputStream(bytes), input);
    var channel = new EmbeddedChannel(Network.framer());
    byte[] raw = bytes.toByteArray();
    assertFalse(channel.writeInbound(Unpooled.wrappedBuffer(raw, 0, 13)));
    assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(raw, 13, raw.length - 13)));
    for (int i = 0; i < 2; i++) {
      ByteBuf frame = channel.readInbound();
      try {
        assertEquals(input, Wire.decode(frame));
      } finally {
        frame.release();
      }
    }
    assertFalse(channel.finishAndReleaseAll());
  }

  @Test
  void rejectTooLong() {
    var ch = new EmbeddedChannel(Network.framer());
    assertThrows(
        TooLongFrameException.class,
        () -> ch.writeInbound(Unpooled.buffer().writeZero(12).writeInt(65535)));
    ch.finishAndReleaseAll();
  }
}
