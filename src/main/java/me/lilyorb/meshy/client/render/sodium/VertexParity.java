package me.lilyorb.meshy.client.render.sodium;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import me.lilyorb.meshy.client.render.sodium.SodiumMeshAudit.NativeSectionDump;

public final class VertexParity {
    private VertexParity() {}
    public record Point(int x, int y, int z) {
        int get(final int i) { return i == 0 ? x : i == 1 ? y : z; }
        public double local(final int i) { return get(i) / 32768.0 - 8; }
    }
    public record Vertex(Point point, int color, int uv, int lightData) {
        int channel(final int i) {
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
    public static List<Triangle> decode(final NativeSectionDump dump) {
        final List<Triangle> triangles = new ArrayList<>();
        visit(dump, triangles::add);
        return triangles;
    }

    private static void visit(final NativeSectionDump dump, final java.util.function.Consumer<Triangle> sink) {
        final Set<Integer> passes = new HashSet<>();
        for (final var pass : dump.passes()) {
            if (pass.pass() < 0 || pass.pass() > 2 || !passes.add(pass.pass()))
                throw new IllegalArgumentException("Invalid or duplicate terrain pass " + pass.pass());
            final var bytes = ByteBuffer.wrap(pass.vertices()).order(ByteOrder.nativeOrder());
            final int[] spans = pass.segments();
            if (spans.length > 14 || spans.length % 2 != 0 || bytes.remaining() % 80 != 0)
                throw new IllegalArgumentException("Incomplete compact vertex data");
            int occupied = 0;
            for (int i = 0; i < spans.length; i += 2) {
                final int n = spans[i];
                final int facing = spans[i + 1];
                if (facing < 0 || facing > 6 || n > 0 && (occupied & 1 << facing) != 0)
                    throw new IllegalArgumentException("Invalid or duplicate culling segment " + facing);
                if (n > 0) occupied |= 1 << facing;
                if (n < 0 || n % 4 != 0 || n > bytes.remaining() / 20)
                    throw new IllegalArgumentException("Bad vertex segment");
                for (int k = 0; k < n; k += 4) {
                    final Vertex a = vertex(bytes);
                    final Vertex b = vertex(bytes);
                    final Vertex c = vertex(bytes);
                    final Vertex d = vertex(bytes);
                    final var first = new Triangle(pass.pass(), facing, a, b, c);
                    final var second = new Triangle(pass.pass(), facing, c, d, a);
                    if (Direction.normal(first).zero() || Direction.normal(second).zero())
                        throw new IllegalArgumentException("Degenerate quad in pass " + pass.pass()
                                + " at byte " + (bytes.position() - 80));
                    sink.accept(first);
                    sink.accept(second);
                }
            }
            if (bytes.hasRemaining()) throw new IllegalArgumentException("Unaccounted vertex data");
        }
    }

    static Vertex vertex(final ByteBuffer data) {
        final int hi = data.getInt();
        final int lo = data.getInt();
        if (((hi | lo) & 0xc0000000) != 0)
            throw new IllegalArgumentException("Unsupported position bits at byte " + (data.position()-8));
        final Point p = new Point(coord(hi,lo,0), coord(hi,lo,10), coord(hi,lo,20));
        return new Vertex(p, data.getInt(), data.getInt(), data.getInt());
    }
    static int coord(final int hi, final int lo, final int shift) {
        return (hi >>> shift & 1023) << 10 | (lo >>> shift & 1023);
    }

    private static long gcd(long a, long b) {
        a = Math.abs(a); b = Math.abs(b);
        while (b != 0) { final long r = a % b; a = b; b = r; }
        return a;
    }

    private record Direction(long x, long y, long z) {
        static Direction of(final long x, final long y, final long z) {
            final long f = gcd(gcd(x, y), z);
            return f == 0 ? new Direction(0, 0, 0) : new Direction(x/f, y/f, z/f);
        }
        boolean zero() { return (x | y | z) == 0; }
        static Direction normal(final Triangle t) {
            final Point a = t.a.point;
            Point b = t.b.point;
            final Point c = t.c.point;
            final long x = b.x-a.x;
            long y = b.y-a.y;
            final long z = b.z-a.z;
            final long u = c.x-a.x;
            long v = c.y-a.y;
            final long w = c.z-a.z;
            return of(y*w-z*v, z*u-x*w, x*v-y*u);
        }
    }

    
    
    
    private record Slope(long u, long v, long denominator) {
        static Slope of(final Triangle t, final Direction n, final int field) {
            final int axis = n.x != 0 ? 0 : n.y != 0 ? 1 : 2;
            final int u = (axis+1)%3;
            final int v = (axis+2)%3;
            final Point a = t.a.point;
            Point b = t.b.point;
            final Point c = t.c.point;
            final long x = b.get(u)-a.get(u);
            final long y = b.get(v)-a.get(v);
            final long z = c.get(u)-a.get(u);
            final long w = c.get(v)-a.get(v);
            final long p = t.b.channel(field)-t.a.channel(field);
            final long q = t.c.channel(field)-t.a.channel(field);
            final long du = p*w-q*y;
            long dv = x*q-z*p;
            final long det = x*w-y*z;
            final long factor = gcd(gcd(du,dv),det) * Long.signum(det);
            return new Slope(du/factor,dv/factor,det/factor);
        }
    }
    private record Edge(int pass, int facing, Direction normal, Direction line, Point endpoint,
                        Object value, Object slope) {}
    private static void edge(final Map<Edge,Integer> map, final Triangle t, final Direction n, final Vertex a, final Vertex b,
                             final int sign, final int field, final Object slope) {
        final long x=b.point.x-a.point.x;
        long y=b.point.y-a.point.y;
        final long z=b.point.z-a.point.z;
        final int order = (x != 0 ? x : y != 0 ? y : z) > 0 ? 1 : -1;
        final Direction line=Direction.of(x*order,y*order,z*order);
        merge(map,new Edge(t.pass,t.facing,n,line,a.point,field == -2 ? a : field < 0 ? 0 : a.channel(field),slope),sign);
        merge(map,new Edge(t.pass,t.facing,n,line,b.point,field == -2 ? b : field < 0 ? 0 : b.channel(field),slope),-sign);
    }
    private static <K> void merge(final Map<K,Integer> map, final K key, final int delta) {
        map.merge(key,delta,(a,b) -> a+b == 0 ? null : a+b);
    }
    public static boolean sameCoverage(final List<Triangle> expected, final List<Triangle> actual) {
        return sameField(expected, actual, -1);
    }

    private static boolean sameField(final List<Triangle> expected, final List<Triangle> actual, final int channel) {
        final Map<Edge,Integer> map = new HashMap<>();
        for (final int sign : new int[]{1,-1}) for (final var t : sign == 1 ? expected : actual) {
            final var n=Direction.normal(t);
            if (n.zero()) throw new IllegalArgumentException("Degenerate triangle");
            Object slope = null;
            if (channel == -2) {
                final List<Slope> profile = new ArrayList<>(FIELDS.length);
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

    private static boolean before(final Point p, final Point q) {
        return p.x != q.x ? p.x < q.x : p.y != q.y ? p.y < q.y : p.z < q.z;
    }

    private static Triangle rotate(final Triangle t) {
        if (before(t.b.point, t.a.point) && before(t.b.point, t.c.point))
            return new Triangle(t.pass, t.facing, t.b, t.c, t.a);
        if (before(t.c.point, t.a.point)) return new Triangle(t.pass, t.facing, t.c, t.a, t.b);
        return t;
    }

    private static Map<Triangle,Integer> unmatched(final NativeSectionDump expected, final NativeSectionDump actual) {
        if (sameBuffers(expected, actual)) {
            visit(expected, ignored -> {});
            return Map.of();
        }
        final Map<Triangle,Integer> remaining = new LinkedHashMap<>();
        visit(expected, t -> merge(remaining, rotate(t), 1));
        visit(actual, t -> merge(remaining, rotate(t), -1));
        return remaining;
    }

    public static List<String> differences(final NativeSectionDump expected, final NativeSectionDump actual) {
        return compare(unmatched(expected,actual));
    }

    private static List<String> compare(final Map<Triangle,Integer> remaining) {
        if (remaining.isEmpty()) return List.of();
        boolean missing = false, extra = false;
        for (final int value : remaining.values()) {
            missing |= value > 0;
            extra |= value < 0;
            if (missing && extra) break;
        }
        if (!extra) return List.of("missing geometry");
        if (!missing) return List.of("unexpected geometry");
        final List<Triangle> a = new ArrayList<>();
        final List<Triangle> b = new ArrayList<>();
        int divisor = 0;
        for (final int count : remaining.values()) {
            divisor = (int) gcd(divisor, count);
            if (divisor == 1) break;
        }
        for (final var entry : remaining.entrySet()) {
            final int count = entry.getValue();
            final var side = count > 0 ? a : b;
            final int copies = Math.abs(count) / divisor;
            for (int i = 0; i < copies; i++) side.add(entry.getKey());
        }
        final List<String> failures=new ArrayList<>();
        if (!sameCoverage(a,b)) {
            if (sameCoverage(withoutRouting(a,true),withoutRouting(b,true))) failures.add("render pass");
            else if (sameCoverage(withoutRouting(a,false),withoutRouting(b,false))) failures.add("culling segment");
            else if (sameCoverage(withoutRouting(withoutRouting(a,true),false),
                    withoutRouting(withoutRouting(b,true),false))) {
                failures.add("render pass");
                failures.add("culling segment");
            } else if (sameCoverage(a, reversed(b))) failures.add("reversed winding");
            else failures.add("surface coverage or mixed orientation");
            return List.copyOf(failures);
        }
        if (sameField(a,b,-2)) return List.of();
        for (int i=0;i<FIELDS.length;i++) if (!sameField(a,b,i)) failures.add(FIELDS[i]);
        if (failures.isEmpty()) failures.add("overlapping attribute association");
        return List.copyOf(failures);
    }

    @FunctionalInterface public interface States { String at(int x, int y, int z); }
    public record Report(List<String> categories, String detail) {}

    public static Report describe(final int sx, final int sy, final int sz, final NativeSectionDump expected,
                                  final NativeSectionDump actual, final States states) {
        final Map<Triangle,Integer> residual = unmatched(expected,actual);
        final List<String> categories = compare(residual);
        if (categories.isEmpty()) return new Report(categories, "MATCH");
        int expectedCount = 0, actualCount = 0;
        for (final int count : residual.values()) {
            if (count > 0) expectedCount += count;
            else actualCount -= count;
        }
        final StringBuilder text = new StringBuilder("section=(").append(sx).append(',').append(sy)
                .append(',').append(sz).append(") ").append(categories)
                .append(" residual triangles before subdivision comparison: native=").append(expectedCount)
                .append(" remote=").append(actualCount);
        for (final int side : new int[]{1,-1}) {
            text.append(side == 1 ? "\n  expected (Sodium)" : "\n  actual (Meshy)");
            int shown = 0;
            for (final var e : residual.entrySet()) {
                if (Integer.signum(e.getValue()) != side) continue;
                final var t=e.getKey();
                final var normal=Direction.normal(t);
                final int[] cell={sx*16,sy*16,sz*16};
                for(int k=0;k<3;k++) {
                    
                    final long n=k==0?normal.x:k==1?normal.y:normal.z;
                    final double center=(t.a.point.local(k)+t.b.point.local(k)+t.c.point.local(k))/3;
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

    private static List<Triangle> withoutRouting(final List<Triangle> source, final boolean pass) {
        final List<Triangle> result = new ArrayList<>(source.size());
        for (final Triangle t : source)
            result.add(new Triangle(pass ? 0 : t.pass(), pass ? t.facing() : 0, t.a(), t.b(), t.c()));
        return result;
    }

    private static List<Triangle> reversed(final List<Triangle> source) {
        final List<Triangle> result = new ArrayList<>(source.size());
        for (final Triangle t : source)
            result.add(new Triangle(t.pass(), t.facing(), t.a(), t.c(), t.b()));
        return result;
    }

    private static boolean sameBuffers(final NativeSectionDump expected, final NativeSectionDump actual) {
        if (expected.passes().size() != actual.passes().size()) return false;
        for (int i = 0; i < expected.passes().size(); i++) {
            final var a = expected.passes().get(i);
            final var b = actual.passes().get(i);
            if (a.pass() != b.pass() || !Arrays.equals(a.segments(), b.segments())
                    || !Arrays.equals(a.vertices(), b.vertices())) return false;
        }
        return true;
    }
}
