package me.lilyorb.meshy.server.diagnostics;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.zip.Deflater;

import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;

final class PacketMeter implements AutoCloseable {
    private final FriendlyByteBuf buffer;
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
        buffer = new FriendlyByteBuf(Unpooled.buffer(8192, 8388608));
        deflater = new Deflater();
    }

    Size measure(final Packet<?> packet) {
        buffer.clear();
        buffer.writeVarInt(net.minecraft.network.ConnectionProtocol.PLAY.getPacketId(
                net.minecraft.network.protocol.PacketFlow.CLIENTBOUND, packet));
        packet.write(buffer);
        return size(buffer, threshold, deflater, scratch);
    }

    Size measure(final Object payload) {
        final var packet = me.lilyorb.meshy.Meshy.CHANNEL.toVanillaPacket(payload,
                net.minecraftforge.network.NetworkDirection.PLAY_TO_CLIENT);
        return measure(packet);
    }

    static Size size(final ByteBuf packet, final int threshold, final Deflater deflater, final byte[] scratch) {
        final int raw = packet.readableBytes();
        int body = raw;
        if (threshold >= 0 && raw < threshold) body++;
        if (threshold >= 0 && raw >= threshold) {
            body = FriendlyByteBuf.getVarIntSize(raw);
            try {
                deflater.setInput(packet.nioBuffer());
                deflater.finish();
                while (!deflater.finished()) body += deflater.deflate(scratch);
            } finally {
                deflater.reset();
            }
        }
        return new Size(raw, body + FriendlyByteBuf.getVarIntSize(body));
    }

    @Override
    public void close() {
        deflater.end();
        buffer.release();
    }
}
