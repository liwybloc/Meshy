package me.lilyorb.meshy.server;

public final class ModelAo {
    @FunctionalInterface public interface Occluder { boolean at(int x, int y, int z); }
    private final int[] values = new int[27];
    private static int index(final int x, final int y, final int z) { return (x+1)*9+(y+1)*3+z+1; }
    public long sample(final Occluder source) {
        for (int x=-1;x<=1;x++) for (int y=-1;y<=1;y++) for (int z=-1;z<=1;z++) {
            if (Math.abs(x)+Math.abs(y)+Math.abs(z)>=2) values[index(x,y,z)] = source.at(x,y,z)?1:0;
        }
        long result=0;
        for (int d=0;d<6;d++) {
            final int axis=d/2;
            final int u=(axis+1)%3;
            final int v=(axis+2)%3;
            final int base=13+((d&1)==0?-1:1)*stride(axis);
            for (int c=0;c<4;c++) {
                final int du=(c>=2?1:-1)*stride(u);
                final int dv=(c==1||c==2?1:-1)*stride(v);
                result |= (long)(values[base+du]+values[base+dv]+values[base+du+dv]) << (d*8+c*2);
            }
        }
        return result;
    }
    private static int stride(final int axis) { return axis==0?9:axis==1?3:1; }
}
