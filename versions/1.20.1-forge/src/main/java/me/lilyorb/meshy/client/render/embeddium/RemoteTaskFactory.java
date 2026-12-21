package me.lilyorb.meshy.client.render.embeddium;

import me.lilyorb.meshy.client.MeshyClient;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;

public interface RemoteTaskFactory {
    void meshy$invalidateClone(long key);
    RemoteMeshTask meshy$createRemote(RenderSection section, int frame, boolean blocking, long capture,
                                      long revision, MeshyClient.SectionData data);
}
