package me.lilyorb.meshy.client.render.sodium;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import me.lilyorb.meshy.client.render.sodium.SodiumMeshAudit.NativeSectionDump;

/** Comparison of actual, copied Sodium compact vertex buffers, independent of any world or model. */
public final class VertexParity {
    private VertexParity() {}
    public record Point(int x, int y, int z) {
        int get(int i) { return i == 0 ? x : i == 1 ? y : z; }
        public double local(int i) { return get(i) / 32768.0 - 8; }
    }
    public record Vertex(Point point, int color, int uv, int lightData) {
        int channel(int i) {
            return switch (i) {
                case 0, 1, 2, 3 -> color >>> (8*i) & 255;
                case 4 -> uv & 32767;
                case 5 -> uv >>> 16 & 32767;
                case 6 -> uv >>> 15 & 1;
                case 7 -> uv >>> 31;
                case 8, 9, 10, 11 -> lightData >>> (8*(i-8)) & 255;
                default -> throw new IllegalArgumentException();
            };
        }
        @Override public String toString() {
            return "(" + point.local(0) + "," + point.local(1) + "," + point.local(2)
                    + ") rgba=" + Integer.toHexString(color) + " uv=" + channel(4) + "/" + channel(5)
                    + " bias=" + channel(6) + "/" + channel(7) + " block=" + channel(8)
                    + " sky=" + channel(9) + " material=" + channel(10) + " draw=" + channel(11);
        }
    }
    public record Triangle(int pass, int facing, Vertex a, Vertex b, Vertex c) {}
    public static List<Triangle> decode(NativeSectionDump dump) {
        List<Triangle> triangles = new ArrayList<>();
        for (var pass : dump.passes()) {
            var bytes = ByteBuffer.wrap(pass.vertices()).order(ByteOrder.nativeOrder());
            int[] spans = pass.segments();
            if (spans.length % 2 != 0 || bytes.remaining() % 80 != 0)
                throw new IllegalArgumentException("Incomplete compact vertex data");
            for (int i = 0; i < spans.length; i += 2) {
                int n = spans[i], facing = spans[i + 1];
                if (n < 0 || n % 4 != 0 || n > bytes.remaining() / 20)
                    throw new IllegalArgumentException("Bad vertex segment");
                for (int k = 0; k < n; k += 4) {
                    Vertex a = vertex(bytes), b = vertex(bytes), c = vertex(bytes), d = vertex(bytes);
                    triangles.add(new Triangle(pass.pass(), facing, a, b, c));
                    triangles.add(new Triangle(pass.pass(), facing, c, d, a));
                }
            }
            if (bytes.hasRemaining()) throw new IllegalArgumentException("Unaccounted vertex data");
        }
        return triangles;
    }

    static Vertex vertex(ByteBuffer data) {
        int hi = data.getInt(), lo = data.getInt();
        Point p = new Point(coord(hi,lo,0), coord(hi,lo,10), coord(hi,lo,20));
        return new Vertex(p, data.getInt(), data.getInt(), data.getInt());
    }
    static int coord(int hi, int lo, int shift) {
        return (hi >>> shift & 1023) << 10 | (lo >>> shift & 1023);
    }

    private static long gcd(long a, long b) {
        a = Math.abs(a); b = Math.abs(b);
        while (b != 0) { long r = a % b; a = b; b = r; }
        return a;
    }

    private record Direction(long x, long y, long z) {
        static Direction of(long x, long y, long z) {
            long f = gcd(gcd(x, y), z);
            return f == 0 ? new Direction(0, 0, 0) : new Direction(x/f, y/f, z/f);
        }
        boolean zero() { return (x | y | z) == 0; }
        static Direction normal(Triangle t) {
            Point a = t.a.point, b = t.b.point, c = t.c.point;
            long x = b.x-a.x, y = b.y-a.y, z = b.z-a.z;
            long u = c.x-a.x, v = c.y-a.y, w = c.z-a.z;
            return of(y*w-z*v, z*u-x*w, x*v-y*u);
        }
    }

    // The boundary of a compact oriented surface with multiplicities uniquely fixes its
    // coverage on a plane. Opposite edges cancel. Collinear subdivisions cancel at each
    // shared endpoint. Opposite normals, cull segments and passes remain distinct.
    private record Slope(long u, long v, long denominator) {
        static Slope of(Triangle t, Direction n, int field) {
            int axis = n.x != 0 ? 0 : n.y != 0 ? 1 : 2;
            int u = (axis+1)%3, v = (axis+2)%3;
            Point a = t.a.point, b = t.b.point, c = t.c.point;
            long x = b.get(u)-a.get(u), y = b.get(v)-a.get(v);
            long z = c.get(u)-a.get(u), w = c.get(v)-a.get(v);
            long p = t.b.channel(field)-t.a.channel(field), q = t.c.channel(field)-t.a.channel(field);
            long du = p*w-q*y, dv = x*q-z*p, det = x*w-y*z;
            long factor = gcd(gcd(du,dv),det) * Long.signum(det);
            return new Slope(du/factor,dv/factor,det/factor);
        }
    }
    private record Edge(int pass, int facing, Direction normal, Direction line, Point endpoint,
                        Object value, Object slope) {}
    private static void edge(Map<Edge,Integer> map, Triangle t, Direction n, Vertex a, Vertex b,
                             int sign, int field, Object slope) {
        long x=b.point.x-a.point.x, y=b.point.y-a.point.y, z=b.point.z-a.point.z;
        int order = (x != 0 ? x : y != 0 ? y : z) > 0 ? 1 : -1;
        Direction line=Direction.of(x*order,y*order,z*order);
        merge(map,new Edge(t.pass,t.facing,n,line,a.point,field == -2 ? a : field < 0 ? 0 : a.channel(field),slope),sign);
        merge(map,new Edge(t.pass,t.facing,n,line,b.point,field == -2 ? b : field < 0 ? 0 : b.channel(field),slope),-sign);
    }
    private static <K> void merge(Map<K,Integer> map,K key,int delta) {
        map.merge(key,delta,(a,b) -> a+b == 0 ? null : a+b);
    }
    public static boolean sameCoverage(List<Triangle> expected, List<Triangle> actual) {
        return sameField(expected, actual, -1);
    }

    private static boolean sameField(List<Triangle> expected, List<Triangle> actual, int channel) {
        Map<Edge,Integer> map = new HashMap<>();
        for (int sign : new int[]{1,-1}) for (var t : sign == 1 ? expected : actual) {
            var n=Direction.normal(t);
            if (n.zero()) throw new IllegalArgumentException("Degenerate triangle");
            Object slope = null;
            if (channel == -2) {
                List<Slope> profile = new ArrayList<>(FIELDS.length);
                for (int k = 0; k < FIELDS.length; k++) profile.add(Slope.of(t,n,k));
                slope = profile;
            } else if (channel >= 0) slope = Slope.of(t,n,channel);
            edge(map,t,n,t.a,t.b,sign,channel,slope);
            edge(map,t,n,t.b,t.c,sign,channel,slope);
            edge(map,t,n,t.c,t.a,sign,channel,slope);
        }
        return map.isEmpty();
    }

    private static final String[] FIELDS = {"red/AO", "green/AO", "blue/AO", "alpha",
            "U", "V", "U bias", "V bias", "block light", "sky light", "material", "draw slot"};

    private static boolean before(Point p, Point q) {
        return p.x != q.x ? p.x < q.x : p.y != q.y ? p.y < q.y : p.z < q.z;
    }

    private static Triangle rotate(Triangle t) {
        if (before(t.b.point, t.a.point) && before(t.b.point, t.c.point))
            return new Triangle(t.pass, t.facing, t.b, t.c, t.a);
        if (before(t.c.point, t.a.point)) return new Triangle(t.pass, t.facing, t.c, t.a, t.b);
        return t;
    }

    private static Map<Triangle,Integer> unmatched(NativeSectionDump expected, NativeSectionDump actual) {
        Map<Triangle,Integer> remaining = new LinkedHashMap<>();
        for (Triangle t : decode(expected)) merge(remaining, rotate(t), 1);
        for (Triangle t : decode(actual)) merge(remaining, rotate(t), -1);
        return remaining;
    }

    public static List<String> differences(NativeSectionDump expected, NativeSectionDump actual) {
        return compare(unmatched(expected,actual));
    }

    private static List<String> compare(Map<Triangle,Integer> remaining) {
        if (remaining.isEmpty()) return List.of();
        List<Triangle> a=new ArrayList<>(), b=new ArrayList<>();
        remaining.forEach((t,count) -> {
            var side = count > 0 ? a : b;
            for (int i=0; i<Math.abs(count); i++) side.add(t);
        });
        List<String> failures=new ArrayList<>();
        if (sameField(a,b,-2)) return List.of();
        if (!sameCoverage(a,b)) failures.add("coverage/winding/pass/culling");
        else for (int i=0;i<FIELDS.length;i++) if (!sameField(a,b,i)) failures.add(FIELDS[i]);
        if (failures.isEmpty()) failures.add("overlapping attribute association");
        return List.copyOf(failures);
    }

    @FunctionalInterface public interface States { String at(int x, int y, int z); }
    public record Report(List<String> categories, String detail) {}

    public static Report describe(int sx, int sy, int sz, NativeSectionDump expected,
                                  NativeSectionDump actual, States states) {
        Map<Triangle,Integer> residual = unmatched(expected,actual);
        List<String> categories = compare(residual);
        if (categories.isEmpty()) return new Report(categories, "MATCH");
        StringBuilder text = new StringBuilder("section=(").append(sx).append(',').append(sy)
                .append(',').append(sz).append(") ").append(categories);
        for (int side : new int[]{1,-1}) {
            text.append(side == 1 ? "\n  expected (Sodium)" : "\n  actual (Meshy)");
            int shown = 0;
            for (var e : residual.entrySet()) {
                if (Integer.signum(e.getValue()) != side) continue;
                var t=e.getKey();
                var normal=Direction.normal(t);
                int[] cell={sx*16,sy*16,sz*16};
                for(int k=0;k<3;k++) {
                    // Sample the cell immediately behind the centroid, one quantization step inward.
                    long n=k==0?normal.x:k==1?normal.y:normal.z;
                    double center=(t.a.point.local(k)+t.b.point.local(k)+t.c.point.local(k))/3;
                    cell[k]+=(int)Math.floor(center-Long.signum(n)/32768.0);
                }
                text.append("\n    world=").append(Arrays.toString(cell)).append(" sampled state=")
                        .append(states.at(cell[0],cell[1],cell[2])).append(" count=").append(Math.abs(e.getValue()))
                        .append(" ").append(t);
                if (++shown == 4) break;
            }
            if (shown == 0) text.append(" no residual triangles");
        }
        return new Report(categories,text.toString());
    }
}
