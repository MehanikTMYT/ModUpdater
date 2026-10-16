package dev.mehanik.modupdater.network;

import dev.mehanik.modupdater.ModUpdater;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * Sent by a dedicated server to joining players: where its updater endpoint is.
 *
 * @param publicUrl explicit endpoint URL, or empty to use http://&lt;address the player joined&gt;:port/
 * @param port HTTP port of the endpoint
 */
public record UpdaterInfoPayload(String publicUrl, int port) implements CustomPacketPayload
{
    public static final Type<UpdaterInfoPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath(ModUpdater.MOD_ID, "server_info"));

    public static final StreamCodec<ByteBuf, UpdaterInfoPayload> STREAM_CODEC = StreamCodec.composite(
        ByteBufCodecs.STRING_UTF8, UpdaterInfoPayload::publicUrl,
        ByteBufCodecs.VAR_INT, UpdaterInfoPayload::port,
        UpdaterInfoPayload::new);

    @Override
    public Type<UpdaterInfoPayload> type()
    {
        return TYPE;
    }
}
