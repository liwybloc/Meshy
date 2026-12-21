package me.lilyorb.meshy.client.render.sodium;

import java.util.*;
import static me.lilyorb.meshy.client.render.embeddium.VertexParity.*;

public final class TriangleCoverage {
    private TriangleCoverage() {}

    public static long gcd(long a, long b) {
        a = Math.abs(a); b = Math.abs(b);
        while (b != 0) { final long r = a % b; a = b; b = r; }
        return a;
    }

    public record Direction(long x, long y, long z) {
        static Direction of(final long x, final long y, final long z) {
            final long f = gcd(gcd(x, y), z);
            return f == 0 ? new Direction(0, 0, 0) : new Direction(x/f, y/f, z/f);
        }
        public boolean zero() { return (x | y | z) == 0; }
        public static Direction normal(final Triangle t) {
            final Point a = t.a().point();
            final Point b = t.b().point();
            final Point c = t.c().point();
            final long x = b.x()-a.x();
            final long y = b.y()-a.y();
            final long z = b.z()-a.z();
            final long u = c.x()-a.x();
            final long v = c.y()-a.y();
            final long w = c.z()-a.z();
            return of(y*w-z*v, z*u-x*w, x*v-y*u);
        }
    }

    private record Slope(long u, long v, long denominator) {
        static Slope of(final Triangle t, final Direction n, final int field) {
            final int axis = n.x() != 0 ? 0 : n.y() != 0 ? 1 : 2;
            final int u = (axis+1)%3;
            final int v = (axis+2)%3;
            final Point a = t.a().point();
            final Point b = t.b().point();
            final Point c = t.c().point();
            final long x = b.get(u)-a.get(u);
            final long y = b.get(v)-a.get(v);
            final long z = c.get(u)-a.get(u);
            final long w = c.get(v)-a.get(v);
            final long p = t.b().channel(field)-t.a().channel(field);
            final long q = t.c().channel(field)-t.a().channel(field);
            final long du = p*w-q*y;
            final long dv = x*q-z*p;
            final long det = x*w-y*z;
            final long factor = gcd(gcd(du,dv),det) * Long.signum(det);
            return new Slope(du/factor,dv/factor,det/factor);
        }
    }
    public record Edge(int pass, int facing, Direction normal, Direction line, Point endpoint,
                        Object value, Object slope) {}
    public static void edge(final Map<Edge,Integer> map, final Triangle t, final Direction n, final Vertex a, final Vertex b,
                             final int sign, final int field, final Object slope) {
        final long x=b.point().x()-a.point().x();
        final long y=b.point().y()-a.point().y();
        final long z=b.point().z()-a.point().z();
        final int order = (x != 0 ? x : y != 0 ? y : z) > 0 ? 1 : -1;
        final Direction line=Direction.of(x*order,y*order,z*order);
        merge(map,new Edge(t.pass(),t.facing(),n,line,a.point(),field == -2 ? a : field < 0 ? 0 : a.channel(field),slope),sign);
        merge(map,new Edge(t.pass(),t.facing(),n,line,b.point(),field == -2 ? b : field < 0 ? 0 : b.channel(field),slope),-sign);
    }
    public static <K> void merge(final Map<K,Integer> map, final K key, final int delta) {
        map.merge(key,delta,(a,b) -> a+b == 0 ? null : a+b);
    }
    public static boolean sameField(final List<Triangle> expected, final List<Triangle> actual, final int channel) {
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
            edge(map,t,n,t.a(),t.b(),sign,channel,slope);
            edge(map,t,n,t.b(),t.c(),sign,channel,slope);
            edge(map,t,n,t.c(),t.a(),sign,channel,slope);
        }
        return map.isEmpty();
    }
}
