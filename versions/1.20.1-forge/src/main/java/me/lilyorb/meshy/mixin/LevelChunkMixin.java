package me.lilyorb.meshy.mixin;

import me.lilyorb.meshy.Meshy;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelChunk.class)
public abstract class LevelChunkMixin {
    @Shadow public abstract Level getLevel();

    @Inject(method = "setBlockState", at = @At("RETURN"))
    private void meshy$invalidate(final BlockPos pos, final BlockState state, final boolean moving,
                                  final CallbackInfoReturnable<BlockState> info) {
        if (info.getReturnValue() != null && this.getLevel() instanceof final ServerLevel level) {
            Meshy.blockChanged(level, pos);
        }
    }
}
