package dev.mehanik.modupdater.standalone;

import java.io.DataInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.module.ModuleDescriptor;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Keeps each side's mods folder to what that side can load, before FML reads it (own implementation of the
 * "one modpack for client and server" idea; files are moved, never renamed in place, so the sync stays consistent).
 * <ul>
 * <li>Dedicated server: a jar whose every {@code @Mod} is {@code dist = CLIENT} moves to {@code modupdater/client-mods/}
 * — it is not loaded by the server and is still served to players.</li>
 * <li>Client: a jar whose every {@code @Mod} is {@code dist = DEDICATED_SERVER} moves to {@code modupdater/disabled/}.</li>
 * <li>Both: several jars of the same primary mod id — the newest version stays, the others move to
 * {@code modupdater/disabled/}.</li>
 * </ul>
 * Conservative by design: a jar is "client-only" only if it also has no common/server mixins and no {@code data/}
 * content; jars without {@code @Mod} (libraries) and jars mixing sides (multi-mod jars such as the Optimization
 * Compendium) always stay. {@code keepInMods} (file names or {@code modid:<id>}) is never touched.
 * JDK-only: runs in early discovery.
 */
public final class SideSorter
{
    public enum Side { CLIENT, DEDICATED_SERVER }

    /** What a jar declares; {@code dists} is the union over all its {@code @Mod} classes (empty = no dist limit). */
    public record JarSides(List<String> modIds, String version, int modClasses, Set<Side> unrestrictedOrDists,
                           boolean anyUnrestricted, boolean commonMixins, boolean hasData)
    {
        boolean clientOnly()
        {
            return modClasses > 0 && !anyUnrestricted && unrestrictedOrDists.equals(EnumSet.of(Side.CLIENT)) && !commonMixins && !hasData;
        }

        boolean serverOnly()
        {
            return modClasses > 0 && !anyUnrestricted && unrestrictedOrDists.equals(EnumSet.of(Side.DEDICATED_SERVER));
        }
    }

    public record Move(Path from, Path to, String reason) {}

    private static final byte[] MOD_DESC = "Lnet/neoforged/fml/common/Mod;".getBytes(StandardCharsets.UTF_8);
    private static final Pattern MOD_ID = Pattern.compile("(?m)^\\s*modId\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern VERSION = Pattern.compile("(?m)^\\s*version\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern MIXIN_CONFIG = Pattern.compile("(?m)^\\s*config\\s*=\\s*\"([^\"]+)\"");

    private final Path modsDir;
    private final Path workDir;
    private final List<String> keep;
    private final Consumer<String> log;

    public SideSorter(final Path modsDir, final Path workDir, final List<String> keepInMods, final Consumer<String> log)
    {
        this.modsDir = modsDir;
        this.workDir = workDir;
        this.keep = keepInMods;
        this.log = log;
    }

    /**
     * Plans the moves for the given running side ({@code true} = dedicated server) without touching files.
     */
    public List<Move> plan(final boolean dedicatedServer, final boolean sortSides, final boolean removeDuplicates) throws IOException
    {
        final Map<Path, JarSides> jars = new LinkedHashMap<>();
        if (!Files.isDirectory(modsDir))
        {
            return List.of();
        }
        final Map<String, Object> cache = loadCache();
        final Map<String, Object> newCache = new LinkedHashMap<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(modsDir, "*.jar"))
        {
            for (final Path jar : files)
            {
                if (isKept(jar) || jar.getFileName().toString().startsWith("modupdater-"))
                {
                    continue;
                }
                final String key = jar.getFileName() + "|" + Files.size(jar) + "|" + Files.getLastModifiedTime(jar).toMillis();
                JarSides sides = fromCache(cache.get(key));
                if (sides == null)
                {
                    try
                    {
                        sides = inspect(jar);
                    }
                    catch (final IOException | RuntimeException e)
                    {
                        log.accept("side check skipped for " + jar.getFileName() + ": " + e);
                        continue;
                    }
                }
                newCache.put(key, toCache(sides));
                jars.put(jar, sides);
            }
        }
        saveCache(newCache);

        final List<Move> moves = new ArrayList<>();
        final Set<Path> moved = new java.util.HashSet<>();
        if (sortSides)
        {
            for (final Map.Entry<Path, JarSides> e : jars.entrySet())
            {
                final JarSides s = e.getValue();
                if (dedicatedServer && s.clientOnly())
                {
                    moves.add(new Move(e.getKey(), workDir.resolve("client-mods").resolve(e.getKey().getFileName()), "client-only (" + String.join(",", s.modIds()) + ")"));
                    moved.add(e.getKey());
                }
                else if (!dedicatedServer && s.serverOnly())
                {
                    moves.add(new Move(e.getKey(), workDir.resolve("disabled").resolve(e.getKey().getFileName()), "dedicated-server-only (" + String.join(",", s.modIds()) + ")"));
                    moved.add(e.getKey());
                }
            }
        }
        if (removeDuplicates)
        {
            final Map<String, List<Path>> byMod = new HashMap<>();
            for (final Map.Entry<Path, JarSides> e : jars.entrySet())
            {
                if (!moved.contains(e.getKey()) && !e.getValue().modIds().isEmpty())
                {
                    byMod.computeIfAbsent(e.getValue().modIds().get(0), k -> new ArrayList<>()).add(e.getKey());
                }
            }
            for (final Map.Entry<String, List<Path>> e : byMod.entrySet())
            {
                if (e.getValue().size() < 2)
                {
                    continue;
                }
                final List<Path> sorted = new ArrayList<>(e.getValue());
                sorted.sort((a, b) -> compareVersions(jars.get(a).version(), jars.get(b).version(), a, b));
                final Path newest = sorted.get(sorted.size() - 1);
                for (final Path old : sorted.subList(0, sorted.size() - 1))
                {
                    moves.add(new Move(old, workDir.resolve("disabled").resolve(old.getFileName()),
                        "older duplicate of " + e.getKey() + " (keeping " + newest.getFileName() + ")"));
                }
            }
        }
        return moves;
    }

    /** Applies planned moves; an existing target is replaced (same file name = same jar). */
    public int apply(final List<Move> moves)
    {
        int done = 0;
        for (final Move m : moves)
        {
            try
            {
                Files.createDirectories(m.to().getParent());
                Files.move(m.from(), m.to(), StandardCopyOption.REPLACE_EXISTING);
                log.accept("moved " + m.from().getFileName() + " -> " + workDir.relativize(m.to()) + ": " + m.reason());
                done++;
            }
            catch (final IOException e)
            {
                log.accept("could not move " + m.from().getFileName() + ": " + e);
            }
        }
        return done;
    }

    private boolean isKept(final Path jar)
    {
        final String name = jar.getFileName().toString();
        if (keep.contains(name))
        {
            return true;
        }
        for (final String rule : keep)
        {
            if (rule.startsWith("modid:"))
            {
                try
                {
                    if (JarInfo.modIds(jar).contains(rule.substring(6)))
                    {
                        return true;
                    }
                }
                catch (final RuntimeException ignored)
                {
                    // unreadable jar: not kept by a mod id rule
                }
            }
        }
        return false;
    }

    /** Reads mods.toml, mixin configs, data/ presence and every {@code @Mod} annotation of a jar. */
    public static JarSides inspect(final Path jar) throws IOException
    {
        try (ZipFile zip = new ZipFile(jar.toFile()))
        {
            ZipEntry toml = zip.getEntry("META-INF/neoforge.mods.toml");
            final String meta = toml == null ? "" : new String(zip.getInputStream(toml).readAllBytes(), StandardCharsets.UTF_8);
            final List<String> ids = new ArrayList<>();
            final Matcher idm = MOD_ID.matcher(modsSections(meta));
            while (idm.find())
            {
                ids.add(idm.group(1));
            }
            final Matcher vm = VERSION.matcher(modsSections(meta));
            String version = vm.find() ? vm.group(1) : "";
            if (version.contains("${"))
            {
                version = manifestVersion(zip);
            }
            boolean commonMixins = false;
            final Matcher mm = MIXIN_CONFIG.matcher(meta);
            while (mm.find())
            {
                final ZipEntry cfg = zip.getEntry(mm.group(1));
                if (cfg == null)
                {
                    continue;
                }
                final Object parsed = Json.parse(new String(zip.getInputStream(cfg).readAllBytes(), StandardCharsets.UTF_8));
                if (parsed instanceof Map<?, ?> map && (nonEmpty(map.get("mixins")) || nonEmpty(map.get("server"))))
                {
                    commonMixins = true;
                }
            }
            boolean hasData = false;
            int modClasses = 0;
            boolean anyUnrestricted = false;
            final Set<Side> dists = EnumSet.noneOf(Side.class);
            final Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements())
            {
                final ZipEntry e = entries.nextElement();
                final String n = e.getName();
                if (n.startsWith("data/") && !e.isDirectory())
                {
                    hasData = true;
                }
                if (!n.endsWith(".class") || n.startsWith("META-INF/"))
                {
                    continue;
                }
                final byte[] bytes = zip.getInputStream(e).readAllBytes();
                if (indexOf(bytes, MOD_DESC) < 0)
                {
                    continue;
                }
                final Set<Side> d = modDists(bytes);
                if (d == null)
                {
                    continue; // references @Mod but is not annotated with it
                }
                modClasses++;
                if (d.isEmpty())
                {
                    anyUnrestricted = true;
                }
                dists.addAll(d);
            }
            return new JarSides(Collections.unmodifiableList(ids), version, modClasses, dists, anyUnrestricted, commonMixins, hasData);
        }
    }

    /** Only the [[mods]] tables (dependency tables also carry modId/version keys). */
    private static String modsSections(final String toml)
    {
        final StringBuilder out = new StringBuilder();
        boolean inMods = false;
        for (final String line : toml.split("\n"))
        {
            final String t = line.trim();
            if (t.startsWith("["))
            {
                inMods = t.startsWith("[[mods]]");
                continue;
            }
            if (inMods)
            {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static String manifestVersion(final ZipFile zip) throws IOException
    {
        final ZipEntry mf = zip.getEntry("META-INF/MANIFEST.MF");
        if (mf == null)
        {
            return "";
        }
        for (final String line : new String(zip.getInputStream(mf).readAllBytes(), StandardCharsets.UTF_8).split("\r?\n"))
        {
            if (line.startsWith("Implementation-Version:"))
            {
                return line.substring("Implementation-Version:".length()).trim();
            }
        }
        return "";
    }

    private static boolean nonEmpty(final Object o)
    {
        return o instanceof List<?> l && !l.isEmpty();
    }

    /**
     * Returns the {@code dist} values of the class's {@code @Mod} annotation (empty set = no restriction), or
     * {@code null} when the class is not annotated with {@code @Mod}.
     */
    static Set<Side> modDists(final byte[] classBytes) throws IOException
    {
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(classBytes));
        if (in.readInt() != 0xCAFEBABE)
        {
            return null;
        }
        in.readUnsignedShort();
        in.readUnsignedShort();
        final int count = in.readUnsignedShort();
        final String[] utf8 = new String[count];
        for (int i = 1; i < count; i++)
        {
            final int tag = in.readUnsignedByte();
            switch (tag)
            {
                case 1 -> utf8[i] = in.readUTF();
                case 3, 4 -> in.skipBytes(4);
                case 5, 6 -> { in.skipBytes(8); i++; }
                case 7, 8, 16, 19, 20 -> in.skipBytes(2);
                case 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                case 15 -> in.skipBytes(3);
                default -> throw new IOException("bad constant pool tag " + tag);
            }
        }
        in.skipBytes(6); // access, this, super
        in.skipBytes(in.readUnsignedShort() * 2);
        for (int section = 0; section < 2; section++)
        {
            final int members = in.readUnsignedShort();
            for (int m = 0; m < members; m++)
            {
                in.skipBytes(6);
                skipAttributes(in);
            }
        }
        final int attrs = in.readUnsignedShort();
        for (int a = 0; a < attrs; a++)
        {
            final String name = utf8[in.readUnsignedShort()];
            final int len = in.readInt();
            if (!"RuntimeVisibleAnnotations".equals(name))
            {
                in.skipBytes(len);
                continue;
            }
            final int annotations = in.readUnsignedShort();
            for (int k = 0; k < annotations; k++)
            {
                final String type = utf8[in.readUnsignedShort()];
                final int pairs = in.readUnsignedShort();
                final Set<Side> dists = EnumSet.noneOf(Side.class);
                for (int p = 0; p < pairs; p++)
                {
                    final String element = utf8[in.readUnsignedShort()];
                    final List<String> enums = new ArrayList<>();
                    readElement(in, utf8, enums);
                    if ("dist".equals(element))
                    {
                        for (final String v : enums)
                        {
                            if (v.equals("CLIENT")) dists.add(Side.CLIENT);
                            if (v.equals("DEDICATED_SERVER")) dists.add(Side.DEDICATED_SERVER);
                        }
                    }
                }
                if ("Lnet/neoforged/fml/common/Mod;".equals(type))
                {
                    return dists.containsAll(EnumSet.allOf(Side.class)) ? EnumSet.noneOf(Side.class) : dists;
                }
            }
        }
        return null;
    }

    private static void skipAttributes(final DataInputStream in) throws IOException
    {
        final int n = in.readUnsignedShort();
        for (int i = 0; i < n; i++)
        {
            in.skipBytes(2);
            in.skipBytes(in.readInt());
        }
    }

    /** Reads one annotation element value; enum constant names are collected. */
    private static void readElement(final DataInputStream in, final String[] utf8, final List<String> enums) throws IOException
    {
        final int tag = in.readUnsignedByte();
        switch (tag)
        {
            case 'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 's', 'c' -> in.skipBytes(2);
            case 'e' -> { in.skipBytes(2); enums.add(utf8[in.readUnsignedShort()]); }
            case '@' -> {
                in.skipBytes(2);
                final int pairs = in.readUnsignedShort();
                for (int p = 0; p < pairs; p++) { in.skipBytes(2); readElement(in, utf8, new ArrayList<>()); }
            }
            case '[' -> {
                final int n = in.readUnsignedShort();
                for (int i = 0; i < n; i++) readElement(in, utf8, enums);
            }
            default -> throw new IOException("bad element tag " + (char) tag);
        }
    }

    private static int indexOf(final byte[] hay, final byte[] needle)
    {
        outer:
        for (int i = 0; i <= hay.length - needle.length; i++)
        {
            for (int j = 0; j < needle.length; j++)
            {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    static int compareVersions(final String a, final String b, final Path pa, final Path pb)
    {
        try
        {
            final int c = ModuleDescriptor.Version.parse(a.isEmpty() ? "0" : a).compareTo(ModuleDescriptor.Version.parse(b.isEmpty() ? "0" : b));
            if (c != 0) return c;
        }
        catch (final IllegalArgumentException ignored)
        {
            final int c = a.compareTo(b);
            if (c != 0) return c;
        }
        // Same declared version (e.g. a re-packed jar): the version in the file name, then the newer file.
        final int byName = compareNumberRuns(pa.getFileName().toString(), pb.getFileName().toString());
        if (byName != 0) return byName;
        try
        {
            return Files.getLastModifiedTime(pa).compareTo(Files.getLastModifiedTime(pb));
        }
        catch (final IOException e)
        {
            return 0;
        }
    }

    /** Compares the digit runs of two names numerically, left to right ("x-0.24.6" < "x-0.24.7"). */
    static int compareNumberRuns(final String a, final String b)
    {
        final java.util.regex.Matcher ma = java.util.regex.Pattern.compile("\\d+").matcher(a);
        final java.util.regex.Matcher mb = java.util.regex.Pattern.compile("\\d+").matcher(b);
        while (ma.find() && mb.find())
        {
            final int c = new java.math.BigInteger(ma.group()).compareTo(new java.math.BigInteger(mb.group()));
            if (c != 0) return c;
        }
        return 0;
    }

    // ---- cache (modupdater/side-cache.json): file name|size|mtime -> inspection result ----

    private Map<String, Object> loadCache()
    {
        try
        {
            final Path f = workDir.resolve("side-cache.json");
            if (Files.exists(f) && Json.parse(Files.readString(f, StandardCharsets.UTF_8)) instanceof Map<?, ?> m)
            {
                final Map<String, Object> out = new HashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
        }
        catch (final IOException | RuntimeException ignored)
        {
            // rebuilt below
        }
        return new HashMap<>();
    }

    private void saveCache(final Map<String, Object> cache)
    {
        try
        {
            Files.createDirectories(workDir);
            Files.writeString(workDir.resolve("side-cache.json"), Json.write(cache), StandardCharsets.UTF_8);
        }
        catch (final IOException e)
        {
            log.accept("could not write side cache: " + e);
        }
    }

    private static Object toCache(final JarSides s)
    {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("modIds", new ArrayList<Object>(s.modIds()));
        m.put("version", s.version());
        m.put("modClasses", (long) s.modClasses());
        final List<Object> d = new ArrayList<>();
        for (final Side x : s.unrestrictedOrDists()) d.add(x.name());
        m.put("dists", d);
        m.put("anyUnrestricted", s.anyUnrestricted());
        m.put("commonMixins", s.commonMixins());
        m.put("hasData", s.hasData());
        return m;
    }

    private static JarSides fromCache(final Object o)
    {
        if (!(o instanceof Map<?, ?> m) || !(m.get("modIds") instanceof List<?> ids) || !(m.get("dists") instanceof List<?> d))
        {
            return null;
        }
        final List<String> modIds = new ArrayList<>();
        for (final Object id : ids) modIds.add(String.valueOf(id));
        final Set<Side> dists = EnumSet.noneOf(Side.class);
        for (final Object x : d) dists.add(Side.valueOf(String.valueOf(x).toUpperCase(Locale.ROOT)));
        return new JarSides(modIds, String.valueOf(m.get("version")), ((Number) m.get("modClasses")).intValue(), dists,
            Boolean.TRUE.equals(m.get("anyUnrestricted")), Boolean.TRUE.equals(m.get("commonMixins")), Boolean.TRUE.equals(m.get("hasData")));
    }
}
