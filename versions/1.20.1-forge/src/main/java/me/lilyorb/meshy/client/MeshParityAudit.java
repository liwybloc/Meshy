package me.lilyorb.meshy.client;

import java.util.*;
import me.lilyorb.meshy.client.render.sodium.*;
import me.lilyorb.meshy.network.*;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MeshParityAudit {
    static final Logger LOGGER = LoggerFactory.getLogger("Meshy parity");
    static volatile ParitySession active;
    private MeshParityAudit() {}

    public static void clear() { active = null; }
    public static void start(final MeshAuditRequestPayload request) {
        active = new ParitySession(request, Minecraft.getInstance().level);
    }

    public static void receiveMesh(final MeshAuditMeshPayload payload) {
        final ParitySession s = active;
        if (s == null || payload.nonce() != s.request.nonce()) return;
        try { s.receive(payload.mesh()); }
        catch (final RuntimeException ex) { s.fail("Mesh input or task creation failed", ex); }
    }

    public static void tick() {
        final ParitySession s = active;
        if (s == null) return;
        if (Minecraft.getInstance().level != s.level) { clear(); return; }
        if (s.ready != null && s.failure.isEmpty() && ++s.delay >= 3 && s.delay % 3 == 0) {
            try {
                s.checkScene();
                s.submit(s.ready);
                s.submitted = true;
            } catch (final RuntimeException ex) {
                if (ex instanceof ParitySession.ScenePending && s.delay < 30) return;
                s.fail("Scene check or build submission failed", ex);
            }
            s.ready = null;
        }
        if (!s.done() && System.nanoTime() - s.deadline < 0) return;
        if (s.failure.isEmpty()) try { s.checkScene(); }
        catch (final RuntimeException ex) { s.fail("Scene changed during the audit", ex); }
        active = null;
        final var result = s.compare();
        try {
            LOGGER.info("Wrote parity report to {}", MeshParityReport.write(result, s.details.toString()));
        } catch (final java.io.IOException ex) {
            LOGGER.error("Could not write parity report", ex);
        }
        if (ClientStreaming.negotiated) me.lilyorb.meshy.Meshy.CHANNEL.sendToServer(result);
    }
}
