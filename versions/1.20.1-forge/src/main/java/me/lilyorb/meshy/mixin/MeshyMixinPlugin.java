package me.lilyorb.meshy.mixin;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public final class MeshyMixinPlugin implements IMixinConfigPlugin {
    public void onLoad(final String pkg) {}
    public String getRefMapperConfig() { return null; }
    public boolean shouldApplyMixin(final String target, final String mixin) {
        if (!mixin.contains(".sodium.")) return true;
        final var file = net.minecraftforge.fml.loading.LoadingModList.get().getModFileById("embeddium");
        return file != null && file.getMods().stream().anyMatch(mod ->
                mod.getModId().equals("embeddium") && me.lilyorb.meshy.mesh.RendererVersion.supported(mod.getVersion().toString()));
    }
    public void acceptTargets(final Set<String> mine, final Set<String> others) {}
    public List<String> getMixins() { return null; }
    public void preApply(final String target, final ClassNode node, final String mixin, final IMixinInfo info) {}
    public void postApply(final String target, final ClassNode node, final String mixin, final IMixinInfo info) {}
}
