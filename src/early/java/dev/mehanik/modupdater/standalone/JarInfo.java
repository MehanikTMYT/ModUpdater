package dev.mehanik.modupdater.standalone;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * JDK-only helpers shared by the mod and the standalone manifest generator: content hash and the mod ids a jar declares.
 */
public final class JarInfo
{
    private static final Pattern MOD_ID = Pattern.compile("^\\s*modId\\s*=\\s*\"([^\"]+)\"");

    private JarInfo()
    {
    }

    /**
     * @param file any file
     * @return lowercase hex SHA-256 of its content
     */
    public static String sha256(final Path file) throws IOException
    {
        final MessageDigest digest;
        try
        {
            digest = MessageDigest.getInstance("SHA-256");
        }
        catch (final NoSuchAlgorithmException e)
        {
            throw new IllegalStateException(e);
        }
        try (InputStream in = Files.newInputStream(file))
        {
            final byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = in.read(buffer)) > 0)
            {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Reads the mod ids declared in {@code [[mods]]} sections of the jar's NeoForge (or legacy Forge) metadata;
     * dependency entries, which also carry {@code modId}, are ignored.
     *
     * @param jar a mod jar
     * @return declared mod ids, empty for libraries, non-mod jars and unreadable files
     */
    public static List<String> modIds(final Path jar)
    {
        final List<String> ids = new ArrayList<>();
        try (ZipFile zip = new ZipFile(jar.toFile()))
        {
            if (zip.getEntry("META-INF/modupdater/modupdater-mod.jar") != null)
            {
                // The updater's outer jar carries no metadata of its own; it is the "modupdater" mod for matching.
                ids.add("modupdater");
                return ids;
            }
            ZipEntry entry = zip.getEntry("META-INF/neoforge.mods.toml");
            if (entry == null)
            {
                entry = zip.getEntry("META-INF/mods.toml");
            }
            if (entry == null)
            {
                return ids;
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8)))
            {
                boolean inMods = false;
                String line;
                while ((line = reader.readLine()) != null)
                {
                    final String trimmed = line.trim();
                    if (trimmed.startsWith("["))
                    {
                        inMods = trimmed.equals("[[mods]]");
                        continue;
                    }
                    if (inMods)
                    {
                        final Matcher matcher = MOD_ID.matcher(line);
                        if (matcher.find())
                        {
                            ids.add(matcher.group(1));
                        }
                    }
                }
            }
        }
        catch (final IOException ignored)
        {
            // Not a readable zip: treat as an unmanaged file.
        }
        return ids;
    }
}
