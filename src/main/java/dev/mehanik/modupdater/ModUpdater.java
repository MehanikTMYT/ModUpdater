package dev.mehanik.modupdater;

import com.mojang.logging.LogUtils;
import dev.mehanik.modupdater.client.UpdaterClient;
import dev.mehanik.modupdater.network.UpdaterInfoPayload;
import dev.mehanik.modupdater.server.ModServeHttp;
import dev.mehanik.modupdater.standalone.ApplyMain;
import dev.mehanik.modupdater.standalone.Syncer;
import dev.mehanik.modupdater.standalone.UpdaterConfig;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import org.slf4j.Logger;

/**
 * Keeps players' mods in sync with the server they play on.
 * <ul>
 * <li>Dedicated server: serves its client-relevant mod set over HTTP ({@link ModServeHttp}) and tells joining players
 * where ({@link UpdaterInfoPayload}).</li>
 * <li>Client: syncs at startup during early mod discovery ({@code early.EarlySyncLocator}); in game it remembers the
 * server's endpoint and warns when the installed set differs ({@link UpdaterClient}).</li>
 * </ul>
 * Anything that could not be swapped at startup (the updater's own jar, locked files) is applied after the game exits
 * by a small helper process.
 */
@Mod(ModUpdater.MOD_ID)
public final class ModUpdater
{
    public static final String MOD_ID = Syncer.SELF_MOD_ID;
    public static final Logger LOGGER = LogUtils.getLogger();

    private static UpdaterConfig config;

    public ModUpdater(final IEventBus modBus, final ModContainer container)
    {
        config = UpdaterConfig.load(configFile());
        modBus.addListener(ModUpdater::registerPayloads);

        if (FMLEnvironment.getDist() == Dist.DEDICATED_SERVER)
        {
            NeoForge.EVENT_BUS.addListener(ModUpdater::onServerStarted);
            NeoForge.EVENT_BUS.addListener(ModUpdater::onServerStopping);
            NeoForge.EVENT_BUS.addListener(ModUpdater::onPlayerLoggedIn);
        }
        else
        {
            UpdaterClient.init();
        }

        // The helper jar is written now: during JVM shutdown the mod class loader no longer serves class bytes.
        try
        {
            writeHelperJar(workDir().resolve("applier.jar"));
        }
        catch (final IOException e)
        {
            LOGGER.error("Could not write the update helper; deferred updates cannot be applied", e);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(ModUpdater::launchApplier, "modupdater-apply"));
        if (Files.exists(workDir().resolve(Syncer.PLAN_FILE)))
        {
            LOGGER.info("Some mod updates are applied after the game exits (see modupdater/pending.plan).");
        }
    }

    public static UpdaterConfig config()
    {
        return config;
    }

    public static Path configFile()
    {
        return FMLPaths.CONFIGDIR.get().resolve("modupdater.json");
    }

    public static Path workDir()
    {
        return FMLPaths.GAMEDIR.get().resolve("modupdater");
    }

    private static void registerPayloads(final RegisterPayloadHandlersEvent event)
    {
        final PayloadRegistrar registrar = event.registrar("1").optional();
        if (FMLEnvironment.getDist() == Dist.CLIENT)
        {
            UpdaterClient.registerPayload(registrar);
        }
        else
        {
            registrar.playToClient(UpdaterInfoPayload.TYPE, UpdaterInfoPayload.STREAM_CODEC);
        }
    }

    private static void onServerStarted(final ServerStartedEvent event)
    {
        ModServeHttp.start(config, FMLPaths.MODSDIR.get(), workDir());
    }

    private static void onServerStopping(final ServerStoppingEvent event)
    {
        ModServeHttp.stop();
    }

    private static void onPlayerLoggedIn(final PlayerEvent.PlayerLoggedInEvent event)
    {
        if (config.serveEnabled && event.getEntity() instanceof ServerPlayer player
            && player.connection.hasChannel(UpdaterInfoPayload.TYPE))
        {
            PacketDistributor.sendToPlayer(player, new UpdaterInfoPayload(config.publicUrl, config.httpPort));
        }
    }

    /** Shutdown hook: start the helper for a pending plan; it waits for this process to exit, then applies it. */
    private static void launchApplier()
    {
        try
        {
            final Path plan = workDir().resolve(Syncer.PLAN_FILE);
            if (!Files.exists(plan))
            {
                return;
            }
            final String java = ProcessHandle.current().info().command().orElse("java");
            new ProcessBuilder(java, "-cp", workDir().resolve("applier.jar").toAbsolutePath().toString(),
                ApplyMain.class.getName(), Long.toString(ProcessHandle.current().pid()), plan.toAbsolutePath().toString())
                .directory(workDir().toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.appendTo(workDir().resolve("apply-stderr.log").toFile()))
                .start();
        }
        catch (final Throwable t)
        {
            System.err.println("[modupdater] could not start the update helper: " + t);
        }
    }

    private static void writeHelperJar(final Path target) throws IOException
    {
        final Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, ApplyMain.class.getName());
        Files.createDirectories(target.getParent());
        try (OutputStream file = Files.newOutputStream(target); JarOutputStream jar = new JarOutputStream(file, manifest))
        {
            for (final Class<?> cls : List.of(ApplyMain.class, ApplyMain.IoAction.class))
            {
                final String entry = cls.getName().replace('.', '/') + ".class";
                // Class#getResourceAsStream resolves inside the mod's own module, where class files are not encapsulated.
                try (InputStream in = cls.getResourceAsStream("/" + entry))
                {
                    if (in == null)
                    {
                        throw new IOException("Missing " + entry);
                    }
                    jar.putNextEntry(new JarEntry(entry));
                    in.transferTo(jar);
                    jar.closeEntry();
                }
            }
        }
    }
}
