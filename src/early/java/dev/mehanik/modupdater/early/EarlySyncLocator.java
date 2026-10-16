package dev.mehanik.modupdater.early;

import dev.mehanik.modupdater.standalone.JarInfo;
import dev.mehanik.modupdater.standalone.SideSorter;
import dev.mehanik.modupdater.standalone.Syncer;
import dev.mehanik.modupdater.standalone.UpdaterConfig;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.progress.ProgressMeter;
import net.neoforged.fml.loading.progress.StartupNotificationManager;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;
import net.neoforged.neoforgespi.locating.IncompatibleFileReporting;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;

/**
 * Early-discovery hook (FML loads it from the mods folder before any mod is read). On the client it first syncs the
 * mods folder with the game server's updater endpoint, so the updated set is what FML then loads. On both sides it then
 * contributes the actual game mod, which ships nested in this jar: FML keeps jars providing early services out of the
 * game layer, so one jar cannot be both.
 * <p>
 * Only JDK, FML SPI and {@code standalone} classes may be referenced here: Minecraft and mod classes do not exist yet.
 */
public final class EarlySyncLocator implements IModFileCandidateLocator
{
    /** Inner game-mod jar, packed by the Gradle build. */
    private static final String NESTED_MOD = "/META-INF/modupdater/modupdater-mod.jar";

    @Override
    public void findCandidates(final ILaunchContext context, final IDiscoveryPipeline pipeline)
    {
        final Path gameDir = context.gameDirectory();
        if (context.getRequiredDistribution() == Dist.CLIENT)
        {
            syncClient(gameDir);
        }
        sortMods(gameDir, context.getRequiredDistribution() == Dist.DEDICATED_SERVER);
        addNestedMod(gameDir.resolve("modupdater"), pipeline);
    }

    /** Extracts the nested game mod (when changed) and hands it to FML like any other mod file. */
    private static void addNestedMod(final Path workDir, final IDiscoveryPipeline pipeline)
    {
        try (InputStream in = EarlySyncLocator.class.getResourceAsStream(NESTED_MOD))
        {
            if (in == null)
            {
                // Development run: the mod comes from the IDE/Gradle output instead.
                return;
            }
            Files.createDirectories(workDir);
            final Path temp = workDir.resolve("modupdater-mod.jar.tmp");
            Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
            final Path target = workDir.resolve("modupdater-mod.jar");
            if (!Files.exists(target) || !JarInfo.sha256(target).equals(JarInfo.sha256(temp)))
            {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            else
            {
                Files.delete(temp);
            }
            pipeline.addPath(target, ModFileDiscoveryAttributes.DEFAULT, IncompatibleFileReporting.ERROR);
        }
        catch (final IOException e)
        {
            ILaunchContext.LOGGER.error("[modupdater] could not unpack the mod", e);
        }
    }

    /** Moves jars this side cannot use and older duplicates out of mods/ before FML reads it (see SideSorter). */
    private static void sortMods(final Path gameDir, final boolean dedicatedServer)
    {
        final UpdaterConfig config = UpdaterConfig.load(gameDir.resolve("config").resolve("modupdater.json"));
        if (!config.sortSides && !config.removeDuplicates)
        {
            return;
        }
        try
        {
            final SideSorter sorter = new SideSorter(gameDir.resolve("mods"), gameDir.resolve("modupdater"), config.keepInMods,
                message -> ILaunchContext.LOGGER.info("[modupdater] {}", message));
            final java.util.List<SideSorter.Move> moves = sorter.plan(dedicatedServer, config.sortSides, config.removeDuplicates);
            if (!moves.isEmpty())
            {
                final int moved = sorter.apply(moves);
                StartupNotificationManager.addModMessage("Mod updater: moved " + moved + " jar(s) out of mods/");
            }
        }
        catch (final Exception e)
        {
            // Never block startup.
            ILaunchContext.LOGGER.warn("[modupdater] mods folder sorting failed: {}", e.toString());
        }
    }

    private static void syncClient(final Path gameDir)
    {
        final UpdaterConfig config = UpdaterConfig.load(gameDir.resolve("config").resolve("modupdater.json"));
        if (!config.syncOnStartup || config.serverUrl.isBlank())
        {
            ILaunchContext.LOGGER.info("[modupdater] startup sync skipped ({})",
                config.serverUrl.isBlank() ? "no server known yet; join a server with the mod once" : "disabled");
            return;
        }

        StartupNotificationManager.addModMessage("Mod updater: checking " + config.serverUrl);
        ProgressMeter bar = null;
        try
        {
            final Syncer syncer = new Syncer(config, gameDir.resolve("mods"), gameDir.resolve("modupdater"),
                message -> ILaunchContext.LOGGER.info("[modupdater] {}", message));
            final Syncer.Plan plan = syncer.plan();
            if (plan.isEmpty())
            {
                ILaunchContext.LOGGER.info("[modupdater] mods match {}", config.serverUrl);
                return;
            }
            bar = StartupNotificationManager.prependProgressBar("Updating mods", Math.max(1, plan.downloads().size()));
            final ProgressMeter meter = bar;
            final Syncer.Result result = syncer.sync(plan, (done, total, name) -> {
                meter.setAbsolute(done);
                if (!name.isEmpty())
                {
                    StartupNotificationManager.addModMessage("Mod updater: downloading " + name);
                }
            });
            StartupNotificationManager.addModMessage("Mod updater: " + result.downloaded() + " updated, " + result.removed() + " removed");
        }
        catch (final Exception e)
        {
            // Never block startup: an unreachable server just means playing with the current set.
            ILaunchContext.LOGGER.warn("[modupdater] startup sync with {} failed: {}", config.serverUrl, e.toString());
            StartupNotificationManager.addModMessage("Mod updater: server unreachable, using installed mods");
        }
        finally
        {
            if (bar != null)
            {
                bar.complete();
            }
        }
    }

    @Override
    public int getPriority()
    {
        // Before the mods-folder locator lists the directory.
        return HIGHEST_SYSTEM_PRIORITY;
    }

    @Override
    public String toString()
    {
        return "modupdater early sync";
    }
}
