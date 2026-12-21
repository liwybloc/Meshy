package me.lilyorb.meshy.client.render.sodium;

import me.lilyorb.meshy.client.MeshyClient;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;

public interface RemoteTaskFactory {
    void meshy$invalidateClone(long key);
    RemoteMeshTask meshy$createRemote(RenderSection section, int frame, boolean blocking, long capture,
                                      long revision, MeshyClient.SectionData data);
}
