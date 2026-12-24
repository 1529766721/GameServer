package arena;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.*;
import io.netty.channel.*;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** 无状态网关。只有登录时查路由，之后每个前端连接独占一条同 EventLoop 的后端连接。 */
final class Gateway {
  private static final Pattern NAME = Pattern.compile("[a-z0-9_]{3,16}");
  private final List<InetSocketAddress> zones;
  private final int limit;
  private final AtomicInteger clients = new AtomicInteger();
  private final LongAdder failures = new LongAdder(), overload = new LongAdder();

  Gateway(String endpoints, int limit) {
    zones = Arrays.stream(endpoints.split(",", -1)).map(String::strip).map(s -> {
      int colon = s.lastIndexOf(':');
      if (colon <= 0) throw new IllegalArgumentException("ZONES 需要 host:port");
      int port = Integer.parseInt(s.substring(colon + 1));
      if (port < 1) throw new IllegalArgumentException("端口必须为正数");
      return InetSocketAddress.createUnresolved(s.substring(0, colon), port);
    }).toList();
    if (limit < 1 || new HashSet<>(zones).size() != zones.size())
      throw new IllegalArgumentException("检查 GATEWAY_LIMIT 和重复区服");
    this.limit = limit;
  }

  Map<String, Object> metrics() {
    return Map.of("role","gateway", "connections",clients.get(), "zones",zones.size(),
        "limit",limit, "upstreamErrors",failures.sum(), "overload",overload.sum());
  }

  // Jump consistent hash。末尾追加区服只影响迁往新区的键；运行中禁止混用两套路由表。
  int zone(String name) {
    long key = 0xcbf29ce484222325L;
    for (byte b : name.toLowerCase(Locale.ROOT).getBytes(UTF_8))
      key = (key ^ (b & 255)) * 0x100000001b3L;
    long bucket = -1, next = 0;
    while (next < zones.size()) {
      bucket = next;
      key = key * 2862933555777941757L + 1;
      next = (long) ((bucket + 1) * (2147483648.0 / ((key >>> 33) + 1)));
    }
    return (int) bucket;
  }

  ChannelHandler handler(Arena.Peer peer) {
    return new Bridge(peer);
  }

  private final class Bridge extends SimpleChannelInboundHandler<Object> {
    final Arena.Peer peer;
    Channel upstream;
    boolean connecting, counted;
    int selected = -1;
    long nextLogin;

    Bridge(Arena.Peer peer) { this.peer = peer; }

    @Override protected void channelRead0(ChannelHandlerContext ctx, Object msg) throws Exception {
      // HTTP 静态资源和指标请求不会到达此处，不能计入游戏连接。
      if (!counted) {
        counted = true;
        if (clients.incrementAndGet() > limit) {
          overload.increment();
          ctx.close();
          return;
        }
      }
      long now = System.nanoTime();
      if (now > peer.deadline) {
        peer.deadline = now + 1_000_000_000L;
        peer.rate = 0;
      }
      if (++peer.rate > 90) { ctx.close(); return; }
      // TCP 连接确定区服后，普通包直接转发，避免重复解码。
      if (msg instanceof ByteBuf b && upstream != null && !connecting) {
        int type = b.getInt(b.readerIndex() + 4);
        if (type != 1001 && type != 1002) {
          if (upstream.isWritable()) upstream.writeAndFlush(b.retain());
          else ctx.close();
          return;
        }
      }
      Wire.Request r = msg instanceof TextWebSocketFrame f
          ? Arena.JSON.fromJson(f.text(), Wire.Request.class) : Wire.decode((ByteBuf) msg);
      if ("ping".equals(r.op()) && upstream == null) { peer.send("pong", true); return; }
      if (connecting) return;
      boolean auth = "login".equals(r.op()) || "register".equals(r.op());
      if (auth) {
        if (now < nextLogin) { peer.send("error", "请稍后再试"); return; }
        nextLogin = now + 1_000_000_000L;
        if (r.name() == null || !NAME.matcher(r.name().toLowerCase(Locale.ROOT)).matches()) {
          peer.send("error", "账号格式错误");
          return;
        }
        int index = zone(r.name());
        if (selected != index) {
          Channel old = upstream;
          upstream = null;
          if (old != null) old.close();
          selected = index;
          open(ctx, r);
          return;
        }
      }
      if (upstream == null) { peer.send("error", "请先登录"); return; }
      if (!upstream.isWritable()) { ctx.close(); return; }
      upstream.writeAndFlush(Wire.request(upstream, r));
    }

    private void open(ChannelHandlerContext ctx, Wire.Request first) {
      connecting = true;
      var target = zones.get(selected);
      // DNS 解析可能阻塞，不能卡住同一 EventLoop 的其他玩家。
      CompletableFuture.supplyAsync(
          () -> new InetSocketAddress(target.getHostString(), target.getPort()),
          command -> Thread.startVirtualThread(command))
          .orTimeout(3, TimeUnit.SECONDS)
          .whenCompleteAsync((address, error) -> {
            if (!ctx.channel().isActive()) return;
            if (error != null || address.isUnresolved()) {
              unavailable(ctx);
              return;
            }
            connectTo(ctx, first, address);
          }, ctx.executor());
    }

    private void unavailable(ChannelHandlerContext ctx) {
      failures.increment();
      selected = -1;
      upstream = null;
      peer.send("error", "所属区服暂不可用，请稍后重试");
      ctx.close();
    }

    private void connectTo(ChannelHandlerContext ctx, Wire.Request first, InetSocketAddress address) {
      var connect = new Bootstrap().group(ctx.channel().eventLoop()).channel(NioSocketChannel.class)
          .option(ChannelOption.TCP_NODELAY, true).option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 3000)
          .handler(new ChannelInitializer<Channel>() {
            protected void initChannel(Channel ch) {
              ch.pipeline().addLast(new LengthFieldBasedFrameDecoder(65552, 12, 4, 0, 0),
                  new SimpleChannelInboundHandler<ByteBuf>() {
                    protected void channelRead0(ChannelHandlerContext back, ByteBuf b) {
                      if (back.channel() != upstream) return;
                      if (!ctx.channel().isWritable()) { ctx.close(); return; }
                      if (peer.web) {
                        var body = b.retainedSlice(b.readerIndex() + Wire.HEADER, b.readableBytes() - Wire.HEADER);
                        ctx.writeAndFlush(b.getInt(b.readerIndex() + 4) == Snapshot.TYPE
                            ? new BinaryWebSocketFrame(body) : new TextWebSocketFrame(body));
                      } else ctx.writeAndFlush(b.retain());
                    }
                    public void channelInactive(ChannelHandlerContext back) {
                      if (back.channel() == upstream && !connecting) ctx.close();
                    }
                    public void exceptionCaught(ChannelHandlerContext back, Throwable t) {
                      failures.increment();
                      back.close();
                    }
                  });
            }
          }).connect(address);
      upstream = connect.channel();
      connect.addListener((ChannelFutureListener) f -> {
        connecting = false;
        if (!ctx.channel().isActive()) { f.channel().close(); return; }
        if (!f.isSuccess()) {
          unavailable(ctx);
          return;
        }
        f.channel().writeAndFlush(Wire.request(f.channel(), first));
      });
    }

    @Override public void channelInactive(ChannelHandlerContext ctx) {
      if (counted) clients.decrementAndGet();
      if (upstream != null) upstream.close();
    }

    @Override public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
      if (evt instanceof io.netty.handler.timeout.IdleStateEvent) ctx.close();
      else ctx.fireUserEventTriggered(evt);
    }

    @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) { ctx.close(); }
  }
}
