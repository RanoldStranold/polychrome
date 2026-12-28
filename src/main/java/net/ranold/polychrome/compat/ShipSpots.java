package net.ranold.polychrome.compat;

import dev.ryanhcode.sable.companion.SableCompanion;
import dev.ryanhcode.sable.companion.SubLevelAccess;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.field.HueField;
import org.jetbrains.annotations.Nullable;

// ship side of VirtualLights, only loaded with sable. game thread
final class ShipSpots {

    private ShipSpots() {
    }

    // light the mod brings from the world onto a ship: color of the world where that block of the ship is now.
    // -1 if there is none or the block is no ship's
    static int color(ClientLevel level, BlockPos plot) {
        Vec3 world = toWorld(level, Vec3.atCenterOf(plot));
        if (world == null) {
            return -1;
        }
        BlockPos at = BlockPos.containing(world);
        int packed = Polychrome.volume().packedAt(at.getX(), at.getY(), at.getZ());
        if (packed == 0) {
            return -1;
        }
        float[] c = HueField.unpackCell(packed);
        float max = Math.max(c[0], Math.max(c[1], c[2]));
        return max <= 0 ? -1 : Math.round(c[0] / max * 255) << 16 | Math.round(c[1] / max * 255) << 8 | Math.round(c[2] / max * 255);
    }

    // null if the position is in no ship's plot
    static @Nullable Vec3 toWorld(ClientLevel level, Vec3 plot) {
        SubLevelAccess ship = SableCompanion.INSTANCE.getContaining(level, plot);
        return ship == null ? null : ship.logicalPose().transformPosition(plot);
    }
}
