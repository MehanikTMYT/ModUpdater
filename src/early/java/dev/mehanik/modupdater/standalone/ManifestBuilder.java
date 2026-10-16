package dev.mehanik.modupdater.standalone;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Builds a manifest from folders of jars; used by the serving game server and by the CLI generator. */
public final class ManifestBuilder
{
    /** Built manifest plus the local file behind each entry name (for serving). */
    public record Result(ManifestData manifest, Map<String, Path> files)
    {
    }

    private final List<ManifestData.Entry> entries = new ArrayList<>();
    private final Map<String, Path> files = new LinkedHashMap<>();

    /**
     * Adds every {@code *.jar} directly inside {@code dir}.
     *
     * @param urlPrefix prefix for entry URLs (e.g. {@code "files/"} or an absolute base URL)
     * @param side side recorded for these entries
     * @param excluded file names or {@code modid:<id>} rules to leave out
     */
    public ManifestBuilder addFolder(final Path dir, final String urlPrefix, final String side, final Collection<String> excluded)
        throws IOException
    {
        if (!Files.isDirectory(dir))
        {
            return this;
        }
        final List<Path> jars;
        try (Stream<Path> list = Files.list(dir))
        {
            jars = list.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar")).sorted().toList();
        }
        for (final Path jar : jars)
        {
            final String name = jar.getFileName().toString();
            final List<String> ids = JarInfo.modIds(jar);
            if (files.containsKey(name) || excluded.contains(name) || ids.stream().anyMatch(id -> excluded.contains("modid:" + id)))
            {
                continue;
            }
            entries.add(new ManifestData.Entry(name, JarInfo.sha256(jar), Files.size(jar),
                urlPrefix + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20"), side, ids));
            files.put(name, jar);
        }
        return this;
    }

    public Result build(final List<String> remove)
    {
        return new Result(new ManifestData(List.copyOf(entries), List.copyOf(remove)), Map.copyOf(files));
    }
}
