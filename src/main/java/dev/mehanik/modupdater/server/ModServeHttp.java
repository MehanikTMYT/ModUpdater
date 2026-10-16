package dev.mehanik.modupdater.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.mehanik.modupdater.ModUpdater;
import dev.mehanik.modupdater.standalone.ManifestBuilder;
import dev.mehanik.modupdater.standalone.UpdaterConfig;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;

/**
 * Dedicated-server side: publishes the server's own client-relevant mods ({@code mods/} minus {@code serverOnly}, plus
 * client-only jars from {@code modupdater/client-mods/}) at {@code /manifest.json} and {@code /files/<name>}.
 */
public final class ModServeHttp
{
    private static HttpServer server;

    private ModServeHttp()
    {
    }

    public static synchronized void start(final UpdaterConfig config, final Path modsDir, final Path workDir)
    {
        if (server != null || !config.serveEnabled || config.httpPort <= 0)
        {
            return;
        }
        try
        {
            final Path clientMods = workDir.resolve("client-mods");
            Files.createDirectories(clientMods);
            final ManifestBuilder.Result built = new ManifestBuilder()
                .addFolder(modsDir, "files/", "both", config.serverOnly)
                .addFolder(clientMods, "files/", "client", config.serverOnly)
                .build(config.removeOnClients);
            final byte[] manifest = built.manifest().toJson().getBytes(StandardCharsets.UTF_8);

            final HttpServer http = HttpServer.create(new InetSocketAddress(config.bindAddress, config.httpPort), 16);
            http.createContext("/manifest.json", exchange -> respond(exchange, 200, "application/json", manifest));
            http.createContext("/files/", exchange -> {
                final String raw = exchange.getRequestURI().getRawPath().substring("/files/".length());
                final Path file = built.files().get(URLDecoder.decode(raw, StandardCharsets.UTF_8));
                if (file == null || !"GET".equals(exchange.getRequestMethod()))
                {
                    respond(exchange, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                exchange.getResponseHeaders().add("Content-Type", "application/java-archive");
                exchange.sendResponseHeaders(200, Files.size(file));
                try (OutputStream out = exchange.getResponseBody())
                {
                    Files.copy(file, out);
                }
            });
            http.setExecutor(Executors.newFixedThreadPool(4, r -> {
                final Thread t = new Thread(r, "modupdater-http");
                t.setDaemon(true);
                return t;
            }));
            http.start();
            server = http;
            ModUpdater.LOGGER.info("Serving {} mod files for clients on {}:{}", built.files().size(), config.bindAddress, config.httpPort);
        }
        catch (final IOException e)
        {
            ModUpdater.LOGGER.error("Could not start the mod updater HTTP endpoint on port {}", config.httpPort, e);
        }
    }

    public static synchronized void stop()
    {
        if (server != null)
        {
            server.stop(0);
            server = null;
        }
    }

    private static void respond(final HttpExchange exchange, final int code, final String type, final byte[] body) throws IOException
    {
        exchange.getResponseHeaders().add("Content-Type", type);
        exchange.sendResponseHeaders(code, body.length);
        try (OutputStream out = exchange.getResponseBody())
        {
            out.write(body);
        }
    }
}
