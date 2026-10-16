package dev.mehanik.modupdater.client;

import dev.mehanik.modupdater.ModUpdater;
import dev.mehanik.modupdater.network.UpdaterInfoPayload;
import dev.mehanik.modupdater.standalone.Syncer;
import dev.mehanik.modupdater.standalone.UpdaterConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

/**
 * Client side in game: remember the joined server's updater endpoint (so the next start syncs from it) and tell the
 * player when the installed mods differ from the server's set.
 */
public final class UpdaterClient
{
    private UpdaterClient()
    {
    }

    public static void init()
    {
        // Nothing to do yet: the startup sync already ran in EarlySyncLocator.
    }

    public static void registerPayload(final PayloadRegistrar registrar)
    {
        registrar.playToClient(UpdaterInfoPayload.TYPE, UpdaterInfoPayload.STREAM_CODEC, UpdaterClient::onServerInfo);
    }

    private static void onServerInfo(final UpdaterInfoPayload payload, final IPayloadContext context)
    {
        final Minecraft minecraft = Minecraft.getInstance();
        final ServerData server = minecraft.getCurrentServer();
        final String url = !payload.publicUrl().isBlank() ? payload.publicUrl()
            : server == null ? "" : "http://" + host(server.ip) + ":" + payload.port() + "/";
        if (url.isEmpty())
        {
            return;
        }

        final UpdaterConfig config = ModUpdater.config();
        if (config.autoRememberServer && !url.equals(config.serverUrl))
        {
            config.serverUrl = url;
            try
            {
                config.save(ModUpdater.configFile());
                ModUpdater.LOGGER.info("Remembered mod update endpoint {}", url);
            }
            catch (final Exception e)
            {
                ModUpdater.LOGGER.warn("Could not save {}", ModUpdater.configFile(), e);
            }
        }

        final UpdaterConfig probe = new UpdaterConfig();
        probe.serverUrl = url;
        probe.mode = config.mode;
        probe.protectedFiles = config.protectedFiles;
        probe.timeoutSeconds = config.timeoutSeconds;
        final Thread check = new Thread(() -> {
            try
            {
                final Syncer.Plan plan = new Syncer(probe, FMLPaths.MODSDIR.get(), ModUpdater.workDir(), ModUpdater.LOGGER::info).plan();
                if (!plan.isEmpty())
                {
                    minecraft.execute(() -> minecraft.gui.getChat().addClientSystemMessage(
                        Component.translatable("modupdater.chat.outdated", plan.downloads().size(), plan.deletes().size())
                            .withStyle(ChatFormatting.GOLD)));
                }
            }
            catch (final Exception e)
            {
                ModUpdater.LOGGER.warn("Mod set check against {} failed: {}", url, e.toString());
            }
        }, "modupdater-check");
        check.setDaemon(true);
        check.start();
    }

    /** Host part of a server address entry ("host", "host:port", "[v6]:port"). */
    private static String host(final String address)
    {
        final String a = address.trim();
        if (a.startsWith("["))
        {
            final int end = a.indexOf(']');
            return end > 0 ? a.substring(0, end + 1) : a;
        }
        final int colon = a.lastIndexOf(':');
        return colon > 0 && a.indexOf(':') == colon ? a.substring(0, colon) : a;
    }
}
