package loadtest;

import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.Path;

/** Runs inside a container that has no network: passes connections on 127.0.0.1:PORT to a Unix
 *  socket mounted from the host. That socket is the container's only way out.
 *  Usage: java Forward.java PORT SOCKET */
public class Forward {
  public static void main(String[] args) throws Exception {
    var server = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[0])));
    var target = UnixDomainSocketAddress.of(Path.of(args[1]));
    System.out.println("forwarding");
    while (true) {
      SocketChannel in = server.accept();
      Thread.ofVirtual().start(() -> {
        try {
          SocketChannel out = SocketChannel.open(target);
          Thread.ofVirtual().start(() -> copy(in, out));
          copy(out, in);
        } catch (Exception e) {
          try { in.close(); } catch (Exception ignored) { }
        }
      });
    }
  }

  /** Copies until the end, then closes both: neither side here uses half-closed connections. */
  static void copy(SocketChannel from, SocketChannel to) {
    var buf = ByteBuffer.allocate(16384);
    try (from; to) {
      while (from.read(buf) >= 0) {
        buf.flip();
        while (buf.hasRemaining()) to.write(buf);
        buf.clear();
      }
    } catch (Exception ignored) { }
  }
}
