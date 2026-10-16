package dev.mehanik.modupdater.standalone;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Builds a manifest for a mods folder that is served over HTTP(S). Runs without Minecraft:
 * <pre>
 * java -jar modupdater-26.1.2-1.0.0.jar &lt;modsDir&gt; &lt;baseUrl&gt; [--out manifest.json]
 *      [--client a.jar,b.jar] [--server c.jar] [--remove old.jar,modid:legacymod]
 * </pre>
 * Every {@code *.jar} directly inside {@code modsDir} becomes an entry with side {@code both} unless listed in
 * {@code --client}/{@code --server}; the download URL is {@code baseUrl + file name}.
 */
public final class GenerateManifest
{
    private GenerateManifest()
    {
    }

    public static void main(final String[] args) throws IOException
    {
        if (args.length < 2)
        {
            System.err.println("Usage: <modsDir> <baseUrl> [--out file] [--client a.jar,b.jar] [--server c.jar] [--remove x.jar,modid:y]");
            System.exit(2);
        }
        final Path modsDir = Path.of(args[0]);
        String baseUrl = args[1];
        if (!baseUrl.endsWith("/"))
        {
            baseUrl += "/";
        }
        Path out = null;
        final Set<String> client = new HashSet<>();
        final Set<String> server = new HashSet<>();
        final List<String> remove = new ArrayList<>();
        for (int i = 2; i + 1 < args.length; i += 2)
        {
            switch (args[i])
            {
                case "--out" -> out = Path.of(args[i + 1]);
                case "--client" -> client.addAll(Arrays.asList(args[i + 1].split(",")));
                case "--server" -> server.addAll(Arrays.asList(args[i + 1].split(",")));
                case "--remove" -> remove.addAll(Arrays.asList(args[i + 1].split(",")));
                default -> throw new IllegalArgumentException("Unknown option " + args[i]);
            }
        }

        final List<Path> jars;
        try (Stream<Path> files = Files.list(modsDir))
        {
            jars = files.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar")).sorted().toList();
        }

        final StringBuilder json = new StringBuilder();
        json.append("{\n  \"version\": 1,\n  \"files\": [\n");
        for (int i = 0; i < jars.size(); i++)
        {
            final Path jar = jars.get(i);
            final String name = jar.getFileName().toString();
            final String side = client.contains(name) ? "client" : server.contains(name) ? "server" : "both";
            json.append("    {\"name\": ").append(quote(name))
                .append(", \"sha256\": ").append(quote(JarInfo.sha256(jar)))
                .append(", \"size\": ").append(Files.size(jar))
                .append(", \"url\": ").append(quote(baseUrl + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20")))
                .append(", \"side\": ").append(quote(side))
                .append(", \"modIds\": [");
            final List<String> ids = JarInfo.modIds(jar);
            for (int k = 0; k < ids.size(); k++)
            {
                json.append(k == 0 ? "" : ", ").append(quote(ids.get(k)));
            }
            json.append("]}").append(i + 1 < jars.size() ? "," : "").append('\n');
        }
        json.append("  ],\n  \"remove\": [");
        for (int i = 0; i < remove.size(); i++)
        {
            json.append(i == 0 ? "" : ", ").append(quote(remove.get(i)));
        }
        json.append("]\n}\n");

        if (out == null)
        {
            System.out.print(json);
        }
        else
        {
            Files.writeString(out, json, StandardCharsets.UTF_8);
            System.err.println("Wrote " + jars.size() + " entries to " + out);
        }
    }

    private static String quote(final String value)
    {
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }
}
