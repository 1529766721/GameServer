package arena;

import static arena.Arena.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.*;
import io.netty.channel.*;
import io.netty.channel.group.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.*;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http.websocketx.*;
import io.netty.handler.timeout.*;
import io.netty.util.concurrent.GlobalEventExecutor;
import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.*;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods = false)
public class Application {
  public static void main(String[] args) throws Exception {
    if (args.length > 0 && args[0].equals("gateway")) {
      var gateway = new Gateway(env("ZONES", ""), Integer.parseInt(env("GATEWAY_LIMIT", "5000")));
      var net = new Network(null, gateway, env("BIND", "127.0.0.1"),
          Integer.parseInt(env("WEB_PORT", "8080")), Integer.parseInt(env("TCP_PORT", "9090")));
      Runtime.getRuntime().addShutdownHook(new Thread(net::close));
      return;
    }
    if (args.length > 0 && !args[0].startsWith("--"))
      throw new IllegalArgumentException("用法: java -jar server.jar [gateway]");
    SpringApplication app = new SpringApplication(Application.class);
    app.setWebApplicationType(WebApplicationType.NONE);
    app.setBannerMode(Banner.Mode.OFF);
    app.run(args);
  }

  static String env(String key, String def) {
    return System.getenv().getOrDefault(key, def);
  }

  @Bean
  Store store() throws Exception {
    return new Store(
        env("DB_URL", "jdbc:h2:./data/arena;MODE=MySQL"),
        env("DB_USER", "sa"),
        env("DB_PASSWORD", ""),
        env("REDIS_HOST", ""));
  }

  @Bean
  Arena arena(Store store) {
    return new Arena(store);
  }

  @Bean
  Network network(Arena arena) throws Exception {
    return new Network(
        arena,
        env("BIND", "127.0.0.1"),
        Integer.parseInt(env("WEB_PORT", "8080")),
        Integer.parseInt(env("TCP_PORT", "9090")));
  }
}

final class Network implements AutoCloseable {
  private static int workerCount() {
    int workers = Integer.parseInt(Application.env("NETTY_WORKERS", "4"));
    if (workers < 1 || workers > 128) throw new IllegalArgumentException("NETTY_WORKERS");
    return workers;
  }

  private final EventLoopGroup boss = new NioEventLoopGroup(1);
  private final EventLoopGroup workers = new NioEventLoopGroup(workerCount());
  private final ChannelGroup all = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
  private final Map<String, byte[]> assets = new HashMap<>();
  private final Arena arena;
  private final Gateway gateway;
  private volatile boolean accepting;
  final int webPort, tcpPort;

  Network(Arena arena, String bind, int web, int tcp) throws Exception {
    this(arena, null, bind, web, tcp);
  }

  Network(Arena arena, Gateway gateway, String bind, int web, int tcp) throws Exception {
    if ((arena == null) == (gateway == null)) throw new IllegalArgumentException();
    this.gateway = gateway;
    this.arena = arena;
    try {
      for (String file : List.of("index.html", "game.js", "style.css")) {
        try (var stream = getClass().getResourceAsStream("/web/" + file)) {
          assets.put("/" + file, stream.readAllBytes());
        }
      }
      webPort = listen(bind, web, true);
      tcpPort = listen(bind, tcp, false);
      accepting = true;
      System.out.printf("Arena | http://%s:%d | TCP %d%n", bind, webPort, tcpPort);
    } catch (Exception e) {
      close();
      throw e;
    }
  }

  static LengthFieldBasedFrameDecoder framer() {
    return new LengthFieldBasedFrameDecoder(4096, 12, 4, 0, 0);
  }

  private int listen(String bind, int port, boolean web) throws Exception {
    Channel server =
        new ServerBootstrap()
            .group(boss, workers)
            .channel(NioServerSocketChannel.class)
            .childOption(ChannelOption.TCP_NODELAY, true)
            .childHandler(
                new ChannelInitializer<SocketChannel>() {
                  protected void initChannel(SocketChannel ch) {
                    all.add(ch);
                    var p = ch.pipeline().addLast(new IdleStateHandler(35, 0, 0));
                    if (web)
                      p.addLast(
                          new HttpServerCodec(),
                          new HttpObjectAggregator(8192),
                          new Pages(),
                          new WebSocketServerProtocolHandler("/ws", null, false, 4096));
                    else p.addLast(framer());
                    var peer = new Arena.Peer(ch, web);
                    p.addLast(gateway == null ? new InputHandler(peer) : gateway.handler(peer));
                  }
                })
            .bind(bind, port)
            .sync()
            .channel();
    all.add(server);
    return ((java.net.InetSocketAddress) server.localAddress()).getPort();
  }

  private final class Pages extends SimpleChannelInboundHandler<FullHttpRequest> {
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
      String path = new QueryStringDecoder(req.uri()).path();
      if (path.equals("/ws")) {
        String origin = req.headers().get("Origin"), host = req.headers().get("Host");
        if (origin != null
            && !origin.equals("http://" + host)
            && !origin.equals("https://" + host)) {
          ctx.close();
          return;
        }
        ctx.fireChannelRead(req.retain());
        return;
      }
      if (path.equals("/")) path = "/index.html";
      boolean probe = path.equals("/readyz") || path.equals("/livez");
      boolean unavailable = path.equals("/readyz") && (!accepting || arena != null && !arena.ready());
      byte[] body = probe ? (unavailable ? "unavailable" : "ok").getBytes(UTF_8) :
          path.equals("/metrics") ? JSON.toJson(gateway == null ? arena.metrics() : gateway.metrics()).getBytes(UTF_8) : assets.get(path);
      var result =
          new DefaultFullHttpResponse(
              HttpVersion.HTTP_1_1,
              body == null ? HttpResponseStatus.NOT_FOUND : unavailable ? HttpResponseStatus.SERVICE_UNAVAILABLE : HttpResponseStatus.OK,
              body == null ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(body));
      String mime = probe ? "text/plain" :
          path.endsWith(".js")
              ? "application/javascript"
              : path.endsWith(".css")
                  ? "text/css"
                  : path.equals("/metrics") ? "application/json" : "text/html";
      result
          .headers()
          .set("Content-Type", mime + "; charset=utf-8")
          .setInt("Content-Length", result.content().readableBytes())
          .set("Connection", "close");
      ctx.writeAndFlush(result).addListener(ChannelFutureListener.CLOSE);
    }
  }

  private final class InputHandler extends SimpleChannelInboundHandler<Object> {
    final Arena.Peer p;
    int last;
    long nextControl;

    InputHandler(Arena.Peer peer) {
      p = peer;
    }

    protected void channelRead0(ChannelHandlerContext ctx, Object msg) throws Exception {
      long now = System.nanoTime();
      if (now > p.deadline) {
        p.deadline = now + 1_000_000_000L;
        p.rate = 0;
      }
      if (++p.rate > 90) {
        ctx.close();
        return;
      }
      Wire.Request r;
      if (msg instanceof TextWebSocketFrame f) r = JSON.fromJson(f.text(), Wire.Request.class);
      else if (msg instanceof ByteBuf b) r = Wire.decode(b);
      else {
        ctx.close();
        return;
      }
      switch (r.op()) {
        case "ping" -> p.send("pong", true);
        case "input" -> {
          // 只读取一次房间队列引用，避免切换对局时将旧输入投到新房间。
          var inputs = p.inputs;
          if (inputs == null || r.seq() <= last) return;
          last = r.seq();
          arena.enqueue(
              inputs, p, new Battle.Input(r.seq(), r.dx(), r.dy(), r.angle(), r.fire(), r.reload()));
        }
        case "login", "register" -> {
          if (now < nextControl) {
            p.send("error", "请稍后再试");
            return;
          }
          nextControl = now + 1_000_000_000L;
          if (p.name != null || p.working) return;
          p.binary = r.binary();
          arena.auth(p, r.name().toLowerCase(Locale.ROOT), r.password(), r.op().equals("register"));
        }
        case "stats", "match", "cancel" -> {
          if (p.name != null) arena.command(p, r.op());
        }
        default -> ctx.close();
      }
    }

    public void userEventTriggered(ChannelHandlerContext c, Object event) {
      if (event instanceof IdleStateEvent) c.close();
      else c.fireUserEventTriggered(event);
    }

    public void channelInactive(ChannelHandlerContext c) {
      arena.disconnect(p);
    }

    public void exceptionCaught(ChannelHandlerContext c, Throwable cause) {
      c.close();
    }
  }

  public void close() {
    boolean running = accepting;
    accepting = false;
    if (running && arena != null) arena.drain();
    all.close().awaitUninterruptibly();
    boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly();
    workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly();
  }
}
