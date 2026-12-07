package edu.campus.circulation.web;

import edu.campus.circulation.repository.DemoDatabase;
import java.net.InetSocketAddress;
import java.nio.file.Path;

/** Network entry point; the desktop entry point remains available without --server. */
public final class ServerApp {
    private ServerApp() {}

    public static void main(String[] args) {
        String code = System.getenv("CAMPUS_DEMO_ACCESS_CODE");
        if (code == null || code.length() < 16) {
            throw new IllegalArgumentException("Set CAMPUS_DEMO_ACCESS_CODE to at least 16 characters.");
        }
        try {
            var database = DemoDatabase.open(Path.of(System.getProperty("campus.demo.db", "data/server-demo.db")));
            var address = new InetSocketAddress(System.getProperty("campus.server.host", "127.0.0.1"),
                    Integer.getInteger("campus.server.port", 8080));
            boolean allowHttpAccounts = Boolean.parseBoolean(System.getenv("CAMPUS_ALLOW_HTTP_ACCOUNTS"));
            var server = new DemoHttpServer(database, address, code, allowHttpAccounts);
            Runtime.getRuntime().addShutdownHook(new Thread(server::close));
            server.start();
            System.out.println("Campus demo listening on " + server.address());
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Unable to start campus demo server", failure);
        }
    }
}
