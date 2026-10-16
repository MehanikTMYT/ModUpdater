package dev.mehanik.modupdater.standalone;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code config/modupdater.json}, shared by client and server. JDK-only because the client reads it during early mod
 * discovery. Unknown keys are dropped and missing ones filled with defaults on every load.
 */
public final class UpdaterConfig
{
    // ---- client ----
    /** Base URL of the updater endpoint of the game server (filled in automatically after joining a server). */
    public String serverUrl = "";
    /** Remember the updater endpoint announced by the last server joined. */
    public boolean autoRememberServer = true;
    /** Sync during early startup, before other mods load. */
    public boolean syncOnStartup = true;
    /**
     * {@code mirror} (default): the mods folder becomes an exact copy of the server's client set — new/missing/changed
     * jars are downloaded and every jar the server does not list is removed (except {@link #protectedFiles}).
     * {@code full}: like mirror, but jars the player added themselves are kept (only older versions of listed mods and
     * jars the updater installed earlier are removed). {@code additive}: never remove anything.
     */
    public String mode = "mirror";
    /** Seconds per network request; startup waits at most about this long for an unreachable server. */
    public int timeoutSeconds = 10;
    /** File names in the mods folder that are never overwritten or removed. */
    public List<String> protectedFiles = new ArrayList<>();

    // ---- server ----
    /** Serve the mod set over HTTP from a dedicated server. */
    public boolean serveEnabled = true;
    /** HTTP port for serving; must be reachable by players. */
    public int httpPort = 25566;
    public String bindAddress = "0.0.0.0";
    /** URL announced to players instead of http://&lt;address they joined&gt;:httpPort/ (e.g. behind a reverse proxy). */
    public String publicUrl = "";
    /** Server mods not sent to clients: file names or {@code modid:<id>}. */
    public List<String> serverOnly = new ArrayList<>();
    /** Manifest {@code remove} rules sent to clients (file names or {@code modid:<id>}). */
    public List<String> removeOnClients = new ArrayList<>();

    // ---- both sides: mods folder hygiene before loading (SideSorter) ----
    /** Move jars the running side cannot use: client-only jars on a dedicated server (to modupdater/client-mods,
     *  still served to players), dedicated-server-only jars on a client (to modupdater/disabled). */
    public boolean sortSides = true;
    /** Keep only the newest jar per primary mod id; older ones move to modupdater/disabled. */
    public boolean removeDuplicates = true;
    /** Never moved by sortSides/removeDuplicates: file names or {@code modid:<id>}. */
    public List<String> keepInMods = new ArrayList<>();

    public static UpdaterConfig load(final Path file)
    {
        final UpdaterConfig c = new UpdaterConfig();
        try
        {
            if (Files.exists(file))
            {
                final Object parsed = Json.parse(Files.readString(file, StandardCharsets.UTF_8));
                if (parsed instanceof Map<?, ?> map)
                {
                    c.serverUrl = str(map, "serverUrl", c.serverUrl);
                    c.autoRememberServer = bool(map, "autoRememberServer", c.autoRememberServer);
                    c.syncOnStartup = bool(map, "syncOnStartup", c.syncOnStartup);
                    c.mode = str(map, "mode", c.mode);
                    c.timeoutSeconds = (int) num(map, "timeoutSeconds", c.timeoutSeconds);
                    c.protectedFiles = strings(map, "protectedFiles");
                    c.serveEnabled = bool(map, "serveEnabled", c.serveEnabled);
                    c.httpPort = (int) num(map, "httpPort", c.httpPort);
                    c.bindAddress = str(map, "bindAddress", c.bindAddress);
                    c.publicUrl = str(map, "publicUrl", c.publicUrl);
                    c.serverOnly = strings(map, "serverOnly");
                    c.removeOnClients = strings(map, "removeOnClients");
                    c.sortSides = bool(map, "sortSides", c.sortSides);
                    c.removeDuplicates = bool(map, "removeDuplicates", c.removeDuplicates);
                    c.keepInMods = strings(map, "keepInMods");
                }
            }
            c.save(file);
        }
        catch (final IOException | RuntimeException e)
        {
            System.err.println("[modupdater] could not read " + file + ", using defaults: " + e);
        }
        return c;
    }

    public void save(final Path file) throws IOException
    {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("serverUrl", serverUrl);
        m.put("autoRememberServer", autoRememberServer);
        m.put("syncOnStartup", syncOnStartup);
        m.put("mode", mode);
        m.put("timeoutSeconds", (long) timeoutSeconds);
        m.put("protectedFiles", new ArrayList<Object>(protectedFiles));
        m.put("serveEnabled", serveEnabled);
        m.put("httpPort", (long) httpPort);
        m.put("bindAddress", bindAddress);
        m.put("publicUrl", publicUrl);
        m.put("serverOnly", new ArrayList<Object>(serverOnly));
        m.put("removeOnClients", new ArrayList<Object>(removeOnClients));
        m.put("sortSides", sortSides);
        m.put("removeDuplicates", removeDuplicates);
        m.put("keepInMods", new ArrayList<Object>(keepInMods));
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.writeString(file, Json.write(m), StandardCharsets.UTF_8);
    }

    private static String str(final Map<?, ?> m, final String k, final String d)
    {
        return m.get(k) instanceof String s ? s : d;
    }

    private static boolean bool(final Map<?, ?> m, final String k, final boolean d)
    {
        return m.get(k) instanceof Boolean b ? b : d;
    }

    private static long num(final Map<?, ?> m, final String k, final long d)
    {
        return m.get(k) instanceof Number n ? n.longValue() : d;
    }

    private static List<String> strings(final Map<?, ?> m, final String k)
    {
        final List<String> out = new ArrayList<>();
        if (m.get(k) instanceof List<?> list)
        {
            for (final Object o : list)
            {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }
}
