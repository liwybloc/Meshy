package me.lilyorb.meshy.client;

import java.util.*;
import me.lilyorb.meshy.client.render.sodium.*;
import me.lilyorb.meshy.client.render.sodium.SodiumMeshAudit.NativeSectionDump;
import me.lilyorb.meshy.mixin.sodium.RenderSectionManagerAccessor;
import me.lilyorb.meshy.network.*;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Audit-only direct submissions. Neither output is installed into the live renderer. */
public final class MeshParityAudit {
    private static final Logger LOGGER = LoggerFactory.getLogger("Meshy parity");
    private static Session active;
    private MeshParityAudit() {}

    public static void clear() { active = null; }
    public static void start(MeshAuditRequestPayload request) {
        active = new Session(request, Minecraft.getInstance().level);
    }

    public static void receiveMesh(MeshAuditMeshPayload payload) {
        Session s = active;
        if (s == null || payload.nonce() != s.request.nonce()) return;
        try { s.receive(payload.mesh()); }
        catch (RuntimeException ex) { s.fail("Mesh input or task creation failed", ex); }
    }

    public static void tick() {
        Session s = active;
        if (s == null) return;
        if (Minecraft.getInstance().level != s.level) { clear(); return; }
        if (s.ready != null && s.failure.isEmpty() && ++s.delay >= 3) {
            try {
                s.checkScene();
                s.submit(s.ready);
                s.submitted = true;
            } catch (RuntimeException ex) { s.fail("Scene check or build submission failed", ex); }
            s.ready = null;
        }
        if (!s.done() && System.nanoTime() < s.deadline) return;
        if (s.failure.isEmpty()) try { s.checkScene(); }
        catch (RuntimeException ex) { s.fail("Scene changed during the audit", ex); }
        active = null;
        var result = s.compare();
        try {
            LOGGER.info("Wrote parity report to {}", MeshParityReport.write(result, s.details.toString()));
        } catch (java.io.IOException ex) {
            LOGGER.error("Could not write parity report", ex);
        }
        if (ClientPlayNetworking.canSend(MeshAuditResultPayload.TYPE)) ClientPlayNetworking.send(result);
    }

    private static final class Session {
        final MeshAuditRequestPayload request;
        final ClientLevel level;
        final long deadline = System.nanoTime() + 30_000_000_000L;
        final List<MeshPayload> pieces = new ArrayList<>();
        final Map<Integer,NativeSectionDump> nativeOutput = new HashMap<>(), remoteOutput = new HashMap<>();
        final Set<Integer> required = new TreeSet<>();
        final StringBuilder details = new StringBuilder();
        String failure = "";
        boolean digestMismatch, submitted;
        int delay;
        List<Assembly.Section> ready;

        void checkScene() {
            long observed = me.lilyorb.meshy.AuditScene.sample(level,request.chunkX(),request.chunkZ());
            details.append("Scene fingerprint ").append(Long.toUnsignedString(observed,16)).append('\n');
            if (observed != request.scene()) throw new IllegalStateException("Native and server inputs differ");
        }

        Session(MeshAuditRequestPayload request, ClientLevel level) {
            this.request = request;
            this.level = level;
            details.append("Chunk ").append(request.chunkX()).append(' ').append(request.chunkZ())
                    .append(" revision ").append(request.revision()).append(" digest ")
                    .append(Long.toUnsignedString(request.contentHash(),16)).append('\n');
        }

        void fail(String message, RuntimeException ex) {
            failure = message;
            details.append(message).append(' ').append(ex).append('\n');
            LOGGER.warn(message, ex);
        }

        void receive(MeshPayload p) {
            if (!failure.isEmpty()) return;
            if (p.chunkX()!=request.chunkX() || p.chunkZ()!=request.chunkZ() || p.revision()!=request.revision()
                    || pieces.size() >= request.partCount()) {
                failure = "Wrong coordinates, revision or extra audit part";
                return;
            }
            pieces.add(p);
            if (pieces.size() < request.partCount()) return;
            digestMismatch = MeshDigest.contentHash(request.sectionCount(),pieces) != request.contentHash();
            if (digestMismatch) { failure = "Server mesh digest mismatch"; return; }
            var batches = MeshBatchPayload.split(-1,request.sectionCount(),false,pieces);
            var all = new Assembly(batches.getFirst(),level.getMinSectionY(),level.getMaxSectionY(),-1);
            for (var b : batches) all.add(b);
            ready = all.finish();
        }

        void submit(List<Assembly.Section> sections) {
            int x = request.chunkX(), z = request.chunkZ();
            var chunk = level.getChunkSource().getChunk(x,z,false);
            var renderer = SodiumWorldRenderer.instanceNullable();
            if (renderer == null || chunk == null) { failure = "Missing client renderer or chunk"; return; }
            var manager = ((SodiumRendererAccess)renderer).meshy$getSectionManager();
            if (manager == null) { failure = "Missing section manager"; return; }
            var registry = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.BIOME);
            for (var data : sections) {
                var nativeSection = chunk.getSection(level.getSectionIndexFromSectionY(data.y()));
                for (int i=0; i<4096; i++) {
                    int id = registry.getId(nativeSection.getBiome(i&15,i>>>8,i>>>4&15).value());
                    int remote = data.biomes()[data.biomes().length == 1 ? 0 : i];
                    if (id != remote) {
                        failure = "Biome mismatch at " + (x*16+(i&15)) + "," + (data.y()*16+(i>>>8))
                                + "," + (z*16+(i>>>4&15)) + " expected " + id + " received " + remote;
                        details.append(failure).append('\n');
                        return;
                    }
                }
                int y = data.y();
                boolean air = chunk.getSection(level.getSectionIndexFromSectionY(y)).hasOnlyAir();
                if (air && data.quads().isEmpty() && data.models().isEmpty()) {
                    details.append("Section ").append(y).append(" air, no native task requested\n");
                    continue;
                }
                required.add(y);
                var section = ((RenderSectionManagerAccessor)manager).meshy$getRenderSections()
                        .getConsistent(SectionPos.asLong(x,y,z));
                if (section == null || section.isDisposed()) { failure = "Missing live render section " + y; return; }
                var reference = NativeAuditScope.create(() -> manager.createRebuildTask(section,0,false,0));
                if (reference == null || reference instanceof RemoteMeshTask) {
                    failure = "Native reference unavailable at section " + y;
                    return;
                }
                var model = new MeshyClient.SectionData(data.quads(),data.models(),data.biomes());
                var production = ((RemoteTaskFactory)manager).meshy$createRemote(section,0,false,0,
                        request.revision(),model);
                schedule(manager,reference,y,false);
                schedule(manager,production,y,true);
            }
            if (required.isEmpty()) failure = "No non-air production outputs to compare";
        }

        void schedule(RenderSectionManager manager, ChunkBuilderMeshingTask task, int y, boolean remote) {
            manager.getBuilder().scheduleTask(task,false,result -> {
                try {
                    ChunkBuildOutput output = result.unwrap();
                    NativeSectionDump dump;
                    try {
                        if ((output instanceof RemoteMeshTask.RemoteBuildOutput) != remote)
                            throw new IllegalStateException("Unexpected renderer output type");
                        dump = SodiumMeshAudit.captureNative(output);
                    } finally { output.destroy(); }
                    Minecraft.getInstance().execute(() -> {
                        if (active != this) return;
                        (remote ? remoteOutput : nativeOutput).put(y,dump);
                    });
                } catch (RuntimeException ex) {
                    Minecraft.getInstance().execute(() -> {
                        if (active == this) fail("Section build failed at " + y,ex);
                    });
                }
            });
        }

        boolean done() {
            return !failure.isEmpty() || submitted && nativeOutput.keySet().containsAll(required)
                    && remoteOutput.keySet().containsAll(required);
        }

        MeshAuditResultPayload compare() {
            int checked = 0, missing = 0, mismatches = 0;
            if (!done()) failure = "Incomplete capture at deadline";
            String first = failure;
            for (int y : required) {
                var expected = nativeOutput.get(y);
                var actual = remoteOutput.get(y);
                if (expected == null || actual == null) {
                    missing++;
                    details.append("Missing build y=").append(y).append(" native=").append(expected != null)
                            .append(" remote=").append(actual != null).append('\n');
                    continue;
                }
                try {
                    var comparison = VertexParity.describe(request.chunkX(),y,request.chunkZ(),expected,actual,
                            (bx,by,bz) -> level.getBlockState(new BlockPos(bx,by,bz)).toString());
                    checked++;
                    details.append("Section ").append(y).append(" native vertices=").append(expected.vertexCount())
                            .append(" Meshy vertices=").append(actual.vertexCount()).append(' ')
                            .append(comparison.detail()).append('\n');
                    if (!comparison.categories().isEmpty()) {
                        mismatches++;
                        if (first.isEmpty()) first = "Section " + y + " " + comparison.categories();
                    }
                } catch (RuntimeException ex) {
                    missing++;
                    details.append("Unresolved section ").append(y).append(' ').append(ex).append('\n');
                    if (first.isEmpty()) first = "Unsupported output at section " + y;
                }
            }
            boolean incomplete = !failure.isEmpty() || missing > 0 || checked == 0;
            details.append("Production vertex comparison ")
                    .append(incomplete ? "INCOMPLETE" : mismatches > 0 ? "FAIL" : "MATCH")
                    .append("\nCompact build buffers only. No GPU readback, sprite names or draw-order proof.\n");
            return new MeshAuditResultPayload(request.nonce(),1,checked,level==null?1:0,0,
                    digestMismatch?1:0,missing,mismatches,incomplete?1:0,first.substring(0,Math.min(256,first.length())));
        }
    }
}
