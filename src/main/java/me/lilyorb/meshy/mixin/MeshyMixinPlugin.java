package me.lilyorb.meshy.mixin;

import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public final class MeshyMixinPlugin implements IMixinConfigPlugin {
    public void onLoad(final String pkg) {}
    public String getRefMapperConfig() { return null; }
    public boolean shouldApplyMixin(final String target, final String mixin) {
        return !mixin.contains(".sodium.") || FabricLoader.getInstance().getModContainer("sodium")
                .map(m -> me.lilyorb.meshy.mesh.RendererVersion.supported(m.getMetadata().getVersion().getFriendlyString())).orElse(false);
    }
    public void acceptTargets(final Set<String> mine, final Set<String> others) {}
    public List<String> getMixins() { return null; }
    public void preApply(final String target, final ClassNode node, final String mixin, final IMixinInfo info) {}
    public void postApply(final String target, final ClassNode node, final String mixin, final IMixinInfo info) {}
}
