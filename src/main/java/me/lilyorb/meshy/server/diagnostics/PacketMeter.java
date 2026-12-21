package me.lilyorb.meshy.server.diagnostics;

import me.lilyorb.meshy.network.LightPayload;
import me.lilyorb.meshy.network.CompressedMeshPayload;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.zip.Deflater;

import me.lilyorb.meshy.network.MeshControlPayload;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.CommonPacketTypes;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.GameProtocols;

final class PacketMeter implements AutoCloseable {
    private final ProtocolInfo<ClientGamePacketListener> protocol;
    private final int customId;
    private final RegistryFriendlyByteBuf buffer;
    private final Deflater deflater;
    private final byte[] scratch = new byte[8192];
    private final int threshold;

    record Size(long raw, long framed) {
        static final Size ZERO = new Size(0, 0);

        Size plus(final Size other) {
            return new Size(raw + other.raw, framed + other.framed);
        }
    }

    PacketMeter(final RegistryAccess registries, final int threshold) {
        this.threshold = threshold;
        protocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registries));
        final int[] id = {-1};
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, index) -> {
            if (CommonPacketTypes.CLIENTBOUND_CUSTOM_PAYLOAD.equals(type)) id[0] = index;
        });
        if (id[0] < 0) throw new IllegalStateException("Missing custom payload packet ID");
        customId = id[0];
        buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(8192, 8388608), registries);
        deflater = new Deflater();
    }

    Size measure(final Packet<? super ClientGamePacketListener> packet) {
        buffer.clear();
        protocol.codec().encode(buffer, packet);
        return size(buffer, threshold, deflater, scratch);
    }

    Size measure(final CustomPacketPayload payload) {
        buffer.clear();
        buffer.writeVarInt(customId);
        buffer.writeIdentifier(payload.type().id());
        switch (payload) {
            case final LightPayload light -> LightPayload.CODEC.encode(buffer, light);
            case final CompressedMeshPayload batch -> CompressedMeshPayload.CODEC.encode(buffer, batch);
            case final MeshControlPayload control -> MeshControlPayload.CODEC.encode(buffer, control);
            default -> throw new IllegalArgumentException("Unexpected bandwidth payload");
        }
        return size(buffer, threshold, deflater, scratch);
    }

    static Size size(final ByteBuf packet, final int threshold, final Deflater deflater, final byte[] scratch) {
        final int raw = packet.readableBytes();
        int body = raw;
        if (threshold >= 0 && raw < threshold) body++;
        if (threshold >= 0 && raw >= threshold) {
            body = VarInt.getByteSize(raw);
            try {
                deflater.setInput(packet.nioBuffer());
                deflater.finish();
                while (!deflater.finished()) body += deflater.deflate(scratch);
            } finally {
                deflater.reset();
            }
        }
        return new Size(raw, body + VarInt.getByteSize(body));
    }

    @Override
    public void close() {
        deflater.end();
        buffer.release();
    }
}
