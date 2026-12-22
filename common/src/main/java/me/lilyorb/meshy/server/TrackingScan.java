package me.lilyorb.meshy.server;

public final class TrackingScan {
    private Object world;
    private Object view;
    private long changes;
    private long center;
    private int region;
    private boolean retry = true;

    public void wake() { retry = true; }

    public boolean begin(final Object world, final Object view, final long changes, final long center,
                         final double localX, final double localZ) {
        final int region = zone(localX) * 5 + zone(localZ);
        if (!retry && this.world == world && this.view == view && this.changes == changes
                && this.center == center && this.region == region) return false;
        this.world = world;
        this.view = view;
        this.changes = changes;
        this.center = center;
        this.region = region;
        retry = false;
        return true;
    }

    private static int zone(final double position) {
        if (position <= 6) return 0;
        if (position < 8) return 1;
        if (position == 8) return 2;
        return position < 10 ? 3 : 4;
    }
}
