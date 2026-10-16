package dev.mehanik.modupdater.standalone;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Client-side synchronisation of the mods folder with a server manifest. JDK-only: runs during early mod discovery.
 * <p>
 * Jars are swapped in place when possible (early discovery happens before other mods are opened). The updater's own
 * jar and anything that cannot be replaced right now goes into {@code pending.plan}, applied after the game exits by
 * {@link ApplyMain}.
 */
public final class Syncer
{
    public static final String PLAN_FILE = "pending.plan";
    public static final String SELF_MOD_ID = "modupdater";
    private static final String INSTALLED_FILE = "installed.txt";
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    /** Download target and the local files it supersedes. */
    public record Download(ManifestData.Entry entry, URI uri)
    {
    }

    /** What has to change locally. */
    public record Plan(List<Download> downloads, Set<Path> deletes)
    {
        public boolean isEmpty()
        {
            return downloads.isEmpty() && deletes.isEmpty();
        }
    }

    /** Outcome of {@link #sync}. */
    public record Result(int downloaded, int removed, int deferred)
    {
    }

    private record LocalJar(Path path, String name, String sha256, List<String> modIds)
    {
        boolean isSelf()
        {
            return modIds.contains(SELF_MOD_ID);
        }
    }

    private final UpdaterConfig config;
    private final Path modsDir;
    private final Path workDir;
    private final Consumer<String> log;
    private final HttpClient http;

    public Syncer(final UpdaterConfig config, final Path modsDir, final Path workDir, final Consumer<String> log)
    {
        this.config = config;
        this.modsDir = modsDir;
        this.workDir = workDir;
        this.log = log;
        this.http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(Math.max(1, config.timeoutSeconds)))
            .build();
    }

    /** @return the manifest URL derived from {@link UpdaterConfig#serverUrl} */
    public static URI manifestUri(final String serverUrl)
    {
        String base = serverUrl.trim();
        if (base.endsWith(".json"))
        {
            return URI.create(base);
        }
        if (!base.endsWith("/"))
        {
            base += "/";
        }
        return URI.create(base).resolve("manifest.json");
    }

    /** Fetches the manifest and computes the plan without touching anything. */
    public Plan plan() throws IOException, InterruptedException
    {
        final URI manifestUri = manifestUri(config.serverUrl);
        final ManifestData manifest = ManifestData.parse(fetch(manifestUri));
        final List<LocalJar> local = scan();

        final Set<String> wantedShas = new LinkedHashSet<>();
        final Set<String> wantedNames = new LinkedHashSet<>();
        final List<ManifestData.Entry> entries = new ArrayList<>();
        for (final ManifestData.Entry entry : manifest.files())
        {
            final String side = entry.side() == null ? "both" : entry.side().toLowerCase(Locale.ROOT);
            if (side.equals("server"))
            {
                continue;
            }
            validate(entry);
            entries.add(entry);
            wantedShas.add(entry.sha256());
            wantedNames.add(entry.name());
        }

        final List<Download> downloads = new ArrayList<>();
        final Set<Path> deletes = new LinkedHashSet<>();
        for (final ManifestData.Entry entry : entries)
        {
            if (local.stream().anyMatch(j -> j.sha256.equals(entry.sha256())))
            {
                continue;
            }
            downloads.add(new Download(entry, manifestUri.resolve(entry.url())));
            for (final LocalJar jar : local)
            {
                final boolean sameMod = jar.modIds.stream().anyMatch(entry.modIds()::contains);
                if (!jar.name.equals(entry.name()) && sameMod && removable(jar, wantedShas))
                {
                    deletes.add(jar.path);
                }
            }
        }

        final boolean additive = "additive".equalsIgnoreCase(config.mode);
        final boolean mirror = "mirror".equalsIgnoreCase(config.mode);
        final Set<String> installed = readInstalled();
        for (final LocalJar jar : local)
        {
            if (additive || !removable(jar, wantedShas) || wantedNames.contains(jar.name))
            {
                continue;
            }
            final boolean ruled = manifest.remove().stream().anyMatch(rule ->
                rule.startsWith("modid:") ? jar.modIds.contains(rule.substring(6)) : jar.name.equals(rule));
            if (ruled || mirror || installed.contains(jar.name))
            {
                deletes.add(jar.path);
            }
        }
        return new Plan(downloads, deletes);
    }

    /**
     * Downloads (SHA-256 verified) and applies the plan. Files that cannot be replaced now are deferred to
     * {@link #PLAN_FILE}.
     *
     * @param progress called with (done, total, file name) before each download
     */
    public Result sync(final Plan plan, final ProgressListener progress) throws IOException, InterruptedException
    {
        final Path staging = workDir.resolve("staging");
        Files.createDirectories(staging);
        final List<String> deferred = new ArrayList<>(readPlan());
        final Set<String> installed = readInstalled();
        final Set<String> selfNames = new LinkedHashSet<>();
        for (final LocalJar jar : scan())
        {
            if (jar.isSelf())
            {
                selfNames.add(jar.name);
            }
        }

        int done = 0;
        int downloaded = 0;
        for (final Download download : plan.downloads())
        {
            progress.onProgress(done++, plan.downloads().size(), download.entry().name());
            final Path staged = staging.resolve(download.entry().name());
            fetchFile(download, staged);
            final Path target = modsDir.resolve(download.entry().name());
            final boolean self = download.entry().modIds().contains(SELF_MOD_ID) || selfNames.contains(download.entry().name());
            if (self || !tryMove(staged, target))
            {
                deferred.add("MOVE\t" + staged.toAbsolutePath() + "\t" + target.toAbsolutePath());
            }
            installed.add(download.entry().name());
            downloaded++;
        }
        progress.onProgress(done, plan.downloads().size(), "");

        int removed = 0;
        for (final Path path : plan.deletes())
        {
            final String name = path.getFileName().toString();
            if (selfNames.contains(name) || !tryDelete(path))
            {
                deferred.add("DELETE\t" + path.toAbsolutePath());
            }
            installed.remove(name);
            removed++;
        }

        writeInstalled(installed);
        final Path planFile = workDir.resolve(PLAN_FILE);
        if (deferred.isEmpty())
        {
            Files.deleteIfExists(planFile);
        }
        else
        {
            Files.write(planFile, deferred, StandardCharsets.UTF_8);
        }
        log.accept("Mod sync: " + downloaded + " downloaded, " + removed + " removed, " + deferred.size() + " deferred to exit.");
        return new Result(downloaded, removed, deferred.size());
    }

    /** Progress callback for downloads. */
    @FunctionalInterface
    public interface ProgressListener
    {
        void onProgress(int done, int total, String current);
    }

    private boolean removable(final LocalJar jar, final Set<String> wantedShas)
    {
        return !wantedShas.contains(jar.sha256) && !config.protectedFiles.contains(jar.name);
    }

    private void validate(final ManifestData.Entry entry) throws IOException
    {
        final String n = entry.name();
        if (n == null || !n.endsWith(".jar") || n.contains("/") || n.contains("\\") || n.startsWith(".") || n.contains(".."))
        {
            throw new IOException("Unsafe file name in manifest: " + n);
        }
        if (entry.sha256() == null || !SHA256.matcher(entry.sha256()).matches())
        {
            throw new IOException("Manifest entry " + n + " has no valid sha256");
        }
        if (entry.url() == null || entry.url().isBlank())
        {
            throw new IOException("Manifest entry " + n + " has no url");
        }
    }

    private List<LocalJar> scan() throws IOException
    {
        final List<LocalJar> jars = new ArrayList<>();
        if (!Files.isDirectory(modsDir))
        {
            return jars;
        }
        try (Stream<Path> files = Files.list(modsDir))
        {
            for (final Path p : files.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar")).toList())
            {
                jars.add(new LocalJar(p, p.getFileName().toString(), JarInfo.sha256(p), JarInfo.modIds(p)));
            }
        }
        return jars;
    }

    private String fetch(final URI uri) throws IOException, InterruptedException
    {
        final HttpResponse<String> response = http.send(request(uri), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200)
        {
            throw new IOException("HTTP " + response.statusCode() + " for " + uri);
        }
        return response.body();
    }

    private void fetchFile(final Download download, final Path target) throws IOException, InterruptedException
    {
        final ManifestData.Entry entry = download.entry();
        final Path part = target.resolveSibling(target.getFileName() + ".part");
        final HttpResponse<InputStream> response = http.send(request(download.uri()), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body())
        {
            if (response.statusCode() != 200)
            {
                throw new IOException("HTTP " + response.statusCode() + " for " + download.uri());
            }
            Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING);
        }
        if (entry.size() >= 0 && Files.size(part) != entry.size())
        {
            Files.deleteIfExists(part);
            throw new IOException("Size mismatch for " + entry.name());
        }
        final String sha = JarInfo.sha256(part);
        if (!sha.equals(entry.sha256()))
        {
            Files.deleteIfExists(part);
            throw new IOException("SHA-256 mismatch for " + entry.name());
        }
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private HttpRequest request(final URI uri)
    {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(Math.max(1, config.timeoutSeconds) * 6L))
            .header("User-Agent", "ModUpdater").GET().build();
    }

    private static boolean tryMove(final Path from, final Path to)
    {
        try
        {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            return true;
        }
        catch (final IOException e)
        {
            return false;
        }
    }

    private static boolean tryDelete(final Path path)
    {
        try
        {
            Files.deleteIfExists(path);
            return true;
        }
        catch (final IOException e)
        {
            return false;
        }
    }

    private List<String> readPlan() throws IOException
    {
        final Path plan = workDir.resolve(PLAN_FILE);
        return Files.exists(plan) ? Files.readAllLines(plan, StandardCharsets.UTF_8) : List.of();
    }

    private Set<String> readInstalled() throws IOException
    {
        final Path file = workDir.resolve(INSTALLED_FILE);
        final Set<String> names = new LinkedHashSet<>();
        if (Files.exists(file))
        {
            for (final String line : Files.readAllLines(file, StandardCharsets.UTF_8))
            {
                if (!line.isBlank())
                {
                    names.add(line.trim());
                }
            }
        }
        return names;
    }

    private void writeInstalled(final Set<String> names) throws IOException
    {
        Files.createDirectories(workDir);
        Files.write(workDir.resolve(INSTALLED_FILE), names, StandardCharsets.UTF_8);
    }
}
