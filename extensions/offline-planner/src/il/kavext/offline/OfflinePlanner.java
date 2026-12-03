package il.kavext.offline;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.zip.GZIPInputStream;

import org.json.JSONArray;
import org.json.JSONObject;

import android.content.Context;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// A trip planner that runs on the phone. It reads Kav's weekly timetable file (KAV6, the public one Kav itself takes
// from GitHub), and answers a search with a connection scan: the earliest way there from the time asked, or the latest
// way leaving that arrives in time, found by scanning the same connections backwards. Scheduled times only.
// Changes between stops and the walks at both ends are straight lines at walking pace; the file has no footpaths.
public class OfflinePlanner implements KavExtension {
    static final String BASE = "https://github.com/ImNoammm/kav/releases/download/timetable/";
    static final ZoneId ZONE = ZoneId.of("Asia/Jerusalem");
    static final long REFRESH_S = 6L * 86_400, STALE_S = 21L * 86_400;
    static final int WINDOW = 4 * 3600, MAX_ALT = 5;
    static final double DETOUR = 1.25, FIRST_LAST_M = 1000, CHANGE_M = 350;
    static final int MIN_CHANGE = 60;

    private static Timetable tt;
    private static String ttStamp = "";

    @Override public void start(final Kav kav) {
        kav.provide("plan.provide", in -> plan(in, kav));
        // Offline mode: while the switch in this extension's settings is on, the tabs Kav asks and shows are this
        // planner's alone. Only when its own tab is among them (the rider has switched its planner on); otherwise the
        // list is left as it is.
        try {
            kav.hook("uk.noammm.kav.data.KavPlan", "plannerTabs", new String[0], null, call -> {
                Object r = call.result();
                if (!(r instanceof List)) return;
                if (!new JSONObject(kav.settings()).optBoolean("offline_mode", false)) return;
                List<Object> mine = new ArrayList<>();
                for (Object k : (List<?>) r) if (k instanceof String && ((String) k).startsWith("ext:") && ((String) k).endsWith("/offline-planner")) mine.add(k);
                if (!mine.isEmpty()) call.setResult(mine);
            });
        } catch (Throwable e) { kav.log("offline mode unavailable: " + e); }
        kav.log("Offline planner ready");
    }

    // ---- the timetable file ----

    static final class Timetable {
        int nS; double[] lat, lon; int[] code; String[] name;
        String[] agency; String[] rShort, rLong; int[] rType, rAgency;
        int[] tripRoute, tripStart, tripDays, stStop, stDep;
        HashMap<Long, int[]> cells = new HashMap<>();
    }

    static final class In {
        final InputStream s; In(InputStream s) { this.s = s; }
        int vi() throws IOException {
            int sh = 0, r = 0, x;
            do {
                x = s.read();
                if (x < 0) throw new IOException("bundle ends early");
                r |= (x & 0x7f) << sh; sh += 7;
                if (sh > 35) throw new IOException("bad varint");
            } while ((x & 0x80) != 0);
            return (r >>> 1) ^ -(r & 1);
        }
        String vs() throws IOException {
            int n = vi();
            if (n < 0 || n > 100_000) throw new IOException("bad string");
            byte[] b = new byte[n];
            int at = 0;
            while (at < n) { int g = s.read(b, at, n - at); if (g < 0) throw new IOException("bundle ends early"); at += g; }
            return new String(b, StandardCharsets.UTF_8);
        }
    }

    static Timetable parse(File f) throws Exception {
        try (InputStream raw = new BufferedInputStream(new GZIPInputStream(new BufferedInputStream(new FileInputStream(f), 1 << 16), 1 << 16), 1 << 16)) {
            byte[] m = new byte[4];
            if (raw.read(m) != 4 || !"KAV6".equals(new String(m, StandardCharsets.US_ASCII))) throw new IOException("not a KAV6 bundle");
            In in = new In(raw);
            Timetable t = new Timetable();
            int nS = in.vi(), nR = in.vi(), nT = in.vi(), nC = in.vi(), nST = in.vi();
            if (nS < 1 || nS > 1_000_000 || nR < 0 || nT < 1 || nT > 5_000_000 || nST < 1 || nST > 60_000_000) throw new IOException("bundle sizes look wrong");
            t.nS = nS;
            t.agency = new String[in.vi()];
            for (int i = 0; i < t.agency.length; i++) t.agency[i] = in.vs();
            for (int i = 0; i < nC; i++) in.vs();
            t.name = new String[nS]; t.lat = new double[nS]; t.lon = new double[nS]; t.code = new int[nS];
            long la = 0, lo = 0;
            for (int i = 0; i < nS; i++) {
                la += in.vi(); lo += in.vi();
                t.lat[i] = la / 1e5; t.lon[i] = lo / 1e5;
                t.code[i] = in.vi(); in.vi(); t.name[i] = in.vs();
            }
            t.rShort = new String[nR]; t.rLong = new String[nR]; t.rType = new int[nR]; t.rAgency = new int[nR];
            for (int i = 0; i < nR; i++) { t.rShort[i] = in.vs(); t.rLong[i] = in.vs(); t.rType[i] = in.vi(); t.rAgency[i] = in.vi(); }
            t.tripRoute = new int[nT]; t.tripStart = new int[nT + 1]; t.tripDays = new int[nT];
            t.stStop = new int[nST]; t.stDep = new int[nST];
            int k = 0;
            for (int i = 0; i < nT; i++) {
                t.tripRoute[i] = in.vi(); t.tripDays[i] = in.vi();
                int n = in.vi();
                if (n < 0 || k + n > nST) throw new IOException("trip sizes look wrong");
                int pt = in.vi(), ps = 0;
                t.tripStart[i] = k;
                for (int j = 0; j < n; j++) {
                    int d = pt + in.vi() + in.vi(); int s = ps + in.vi();
                    if (s < 0 || s >= nS) throw new IOException("stop out of range");
                    t.stDep[k] = d; t.stStop[k] = s; k++;
                    pt = d; ps = s;
                }
            }
            t.tripStart[nT] = k;
            if (k != nST) throw new IOException("stop time count differs");
            for (int i = 0; i < nS; i++) {
                long key = cell(t.lat[i], t.lon[i]);
                int[] old = t.cells.get(key);
                int[] nw = old == null ? new int[] {i} : Arrays.copyOf(old, old.length + 1);
                if (old != null) nw[old.length] = i;
                t.cells.put(key, nw);
            }
            return t;
        }
    }

    static long cell(double la, double lo) { return ((long) Math.floor(la * 100)) * 100_000L + (long) Math.floor(lo * 100); }

    static double metres(double a1, double o1, double a2, double o2) {
        double dy = (a2 - a1) * 111_320.0, dx = (o2 - o1) * 111_320.0 * Math.cos(Math.toRadians((a1 + a2) / 2));
        return Math.sqrt(dx * dx + dy * dy);
    }

    // Stops within r metres of a point, nearest first.
    static int[] near(Timetable t, double la, double lo, double r) {
        int span = (int) Math.ceil(r / 1100.0);
        long base = cell(la, lo);
        List<int[]> found = new ArrayList<>();
        for (int dy = -span; dy <= span; dy++) for (int dx = -span; dx <= span; dx++) {
            int[] c = t.cells.get(base + dy * 100_000L + dx);
            if (c == null) continue;
            for (int s : c) { double d = metres(la, lo, t.lat[s], t.lon[s]); if (d <= r) found.add(new int[] {s, (int) d}); }
        }
        Collections.sort(found, (a, b) -> Integer.compare(a[1], b[1]));
        int[] out = new int[found.size()];
        for (int i = 0; i < out.length; i++) out[i] = found.get(i)[0];
        return out;
    }

    // The timetable in memory, fetched or refreshed when it is a week old and the phone is online.
    static synchronized Timetable timetable(Context ctx, Kav kav) throws Exception {
        File dir = new File(ctx.getFilesDir(), "offline-planner");
        dir.mkdirs();
        File body = new File(dir, "il.kav.gz"), man = new File(dir, "manifest.json");
        long now = System.currentTimeMillis() / 1000;
        boolean have = body.isFile() && man.isFile();
        if (!have || now - body.lastModified() / 1000 > REFRESH_S) {
            try { refresh(dir, body, man, have, kav); } catch (Exception e) { kav.log("refresh failed: " + e); }
        }
        if (!body.isFile() || !man.isFile()) throw new IOException("no timetable and no way to get one");
        if (now - body.lastModified() / 1000 > STALE_S) throw new IOException("the saved timetable is more than 3 weeks old");
        String stamp = body.lastModified() + ":" + body.length();
        if (tt == null || !stamp.equals(ttStamp)) { tt = null; tt = parse(body); ttStamp = stamp; kav.log("timetable read: " + tt.nS + " stops"); }
        return tt;
    }

    static byte[] get(String url, int limit) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000); c.setReadTimeout(25_000);
        c.setRequestProperty("User-Agent", "Kav offline-planner extension");
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            try (InputStream s = c.getInputStream()) {
                byte[] b = new byte[1 << 16]; int n;
                while ((n = s.read(b)) > 0) { out.write(b, 0, n); if (out.size() > limit) throw new IOException("too big"); }
            }
            return out.toByteArray();
        } finally { c.disconnect(); }
    }

    static String hex(byte[] d) { StringBuilder s = new StringBuilder(); for (byte x : d) s.append(String.format("%02x", x)); return s.toString(); }

    static void refresh(File dir, File body, File man, boolean have, Kav kav) throws Exception {
        byte[] m = get(BASE + "manifest.json", 4096);
        JSONObject j = new JSONObject(new String(m, StandardCharsets.UTF_8));
        if (!"KAV6".equals(j.optString("format")) || j.optInt("days") != 7) throw new IOException("manifest not as expected");
        String sha = j.getString("sha256");
        long size = j.getLong("size");
        if (have) {
            JSONObject old = new JSONObject(new String(java.nio.file.Files.readAllBytes(man.toPath()), StandardCharsets.UTF_8));
            if (sha.equals(old.optString("sha256"))) { body.setLastModified(System.currentTimeMillis()); return; }
        }
        if (size < 1000 || size > 60_000_000) throw new IOException("size looks wrong");
        byte[] b = get(BASE + "il.kav.gz", 60_000_000);
        if (b.length != size || !sha.equals(hex(MessageDigest.getInstance("SHA-256").digest(b)))) throw new IOException("checksum differs");
        File tmp = new File(dir, "il.kav.gz.part");
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(b); }
        Timetable check = parse(tmp); // refuse a file that doesn't read
        if (check.nS < 1) throw new IOException("empty");
        if (!tmp.renameTo(body)) throw new IOException("can't save");
        try (FileOutputStream o = new FileOutputStream(man)) { o.write(m); }
        kav.log("timetable refreshed " + j.optString("from"));
    }

    // ---- the search ----

    static final class Conns {
        int n; int[] u, v, d, a, k, key;
        Conns(int cap) { u = new int[cap]; v = new int[cap]; d = new int[cap]; a = new int[cap]; k = new int[cap]; key = new int[cap]; }
        void add(int uu, int vv, int dd, int aa, int kk, int kkey) {
            if (n == u.length) { int c = n * 2; u = Arrays.copyOf(u, c); v = Arrays.copyOf(v, c); d = Arrays.copyOf(d, c); a = Arrays.copyOf(a, c); k = Arrays.copyOf(k, c); key = Arrays.copyOf(key, c); }
            u[n] = uu; v[n] = vv; d[n] = dd; a[n] = aa; k[n] = kk; key[n] = kkey; n++;
        }
    }

    // Every connection leaving in [lo, hi] (seconds since 1970), in search time: forward, seconds after lo; backward,
    // seconds before hi with the ends swapped. Sorted by search departure.
    static Conns build(Timetable t, long lo, long hi, boolean backward) {
        Conns c = new Conns(1 << 16);
        LocalDate first = Instant.ofEpochSecond(lo).atZone(ZONE).toLocalDate().minusDays(1);
        LocalDate last = Instant.ofEpochSecond(hi).atZone(ZONE).toLocalDate();
        int di = 0;
        for (LocalDate day = first; !day.isAfter(last); day = day.plusDays(1), di++) {
            long base = day.atStartOfDay(ZONE).toEpochSecond();
            int wd = day.getDayOfWeek().getValue() % 7;
            for (int tr = 0; tr < t.tripRoute.length; tr++) {
                if ((t.tripDays[tr] & (1 << wd)) == 0) continue;
                int s = t.tripStart[tr], e = t.tripStart[tr + 1];
                if (e - s < 2 || base + t.stDep[e - 1] < lo || base + t.stDep[s] > hi) continue;
                for (int k = s; k < e - 1; k++) {
                    long dep = base + t.stDep[k], arr = base + t.stDep[k + 1];
                    if (dep < lo || dep > hi || arr < dep) continue;
                    int su = t.stStop[k], sv = t.stStop[k + 1];
                    if (backward) c.add(sv, su, (int) (hi - arr), (int) (hi - dep), k, tr * 4 + di);
                    else c.add(su, sv, (int) (dep - lo), (int) (arr - lo), k, tr * 4 + di);
                }
            }
        }
        long[] order = new long[c.n];
        for (int i = 0; i < c.n; i++) order[i] = ((long) c.d[i] << 32) | i;
        Arrays.sort(order);
        Conns o = new Conns(Math.max(c.n, 1));
        for (long x : order) { int i = (int) x; o.add(c.u[i], c.v[i], c.d[i], c.a[i], c.k[i], c.key[i]); }
        return o;
    }

    static final class Leg {
        boolean ride; double fla, flo, tla, tlo; long dep, arr; int k0, k1, key; String fromTxt, toTxt;
    }

    // One earliest-arrival scan from start (search seconds). Origins and the destination are stops with the walk to or
    // from them, in seconds. Returns the legs in search order, in search seconds, or null.
    static List<Leg> scan(Timetable t, Conns c, int[] os, int[] ow, int[] ds, int[] dw, int start, double[] pa, double[] pb,
                          double speed, int[] outEnd) {
        int[] arr = new int[t.nS]; Arrays.fill(arr, Integer.MAX_VALUE);
        int[] predC = new int[t.nS], predW = new int[t.nS];
        Arrays.fill(predC, -1); Arrays.fill(predW, -2);
        boolean[] byRide = new boolean[t.nS];
        for (int i = 0; i < os.length; i++) { int a = start + ow[i]; if (a < arr[os[i]]) { arr[os[i]] = a; predW[os[i]] = -1; } }
        int[] dwalk = new int[t.nS]; Arrays.fill(dwalk, -1);
        for (int i = 0; i < ds.length; i++) dwalk[ds[i]] = dw[i];
        HashMap<Integer, Integer> boarded = new HashMap<>();
        HashMap<Integer, int[]> nb = new HashMap<>();
        int best = Integer.MAX_VALUE, bestStop = -1;
        for (int i = 0; i < c.n; i++) {
            if (c.d[i] >= best) break;
            if (c.d[i] < start) continue;
            int u = c.u[i], v = c.v[i];
            Integer on = boarded.get(c.key[i]);
            boolean ok = on != null;
            if (!ok && arr[u] != Integer.MAX_VALUE && arr[u] + (byRide[u] ? MIN_CHANGE : 0) <= c.d[i]) { ok = true; boarded.put(c.key[i], i); }
            if (!ok) continue;
            if (c.a[i] < arr[v] || (c.a[i] == arr[v] && !byRide[v])) {
                arr[v] = c.a[i]; predC[v] = i; predW[v] = -2; byRide[v] = true;
                if (dwalk[v] >= 0 && c.a[i] + dwalk[v] < best) { best = c.a[i] + dwalk[v]; bestStop = v; }
                int[] ns = nb.get(v);
                if (ns == null) { ns = near(t, t.lat[v], t.lon[v], CHANGE_M); nb.put(v, ns); }
                for (int w : ns) {
                    if (w == v) continue;
                    int at = c.a[i] + (int) (metres(t.lat[v], t.lon[v], t.lat[w], t.lon[w]) * DETOUR / speed);
                    if (at < arr[w]) {
                        arr[w] = at; predC[w] = -1; predW[w] = v; byRide[w] = false;
                        if (dwalk[w] >= 0 && at + dwalk[w] < best) { best = at + dwalk[w]; bestStop = w; }
                    }
                }
            }
        }
        if (bestStop < 0) return null;
        // walk back from the destination stop
        List<Leg> rev = new ArrayList<>();
        Leg last = new Leg(); last.ride = false;
        last.fla = t.lat[bestStop]; last.flo = t.lon[bestStop]; last.tla = pb[0]; last.tlo = pb[1];
        last.dep = arr[bestStop]; last.arr = best; rev.add(last);
        int s = bestStop, guard = 0;
        while (guard++ < 60) {
            if (predC[s] >= 0) {
                int ci = predC[s];
                Integer bi = boarded.get(c.key[ci]);
                if (bi == null) return null;
                Leg r = new Leg(); r.ride = true; r.key = c.key[ci];
                r.dep = c.d[bi]; r.arr = c.a[ci]; r.k0 = c.k[bi]; r.k1 = c.k[ci];
                r.fla = t.lat[c.u[bi]]; r.flo = t.lon[c.u[bi]]; r.tla = t.lat[s]; r.tlo = t.lon[s];
                rev.add(r);
                s = c.u[bi];
            } else if (predW[s] >= 0) {
                int p = predW[s];
                Leg w = new Leg(); w.fla = t.lat[p]; w.flo = t.lon[p]; w.tla = t.lat[s]; w.tlo = t.lon[s];
                w.dep = arr[s] - (int) (metres(w.fla, w.flo, w.tla, w.tlo) * DETOUR / speed);
                rev.add(w);
                s = p;
            } else if (predW[s] == -1) {
                int wsec = 0;
                for (int i = 0; i < os.length; i++) if (os[i] == s) wsec = ow[i];
                Leg w = new Leg(); w.fla = pa[0]; w.flo = pa[1]; w.tla = t.lat[s]; w.tlo = t.lon[s];
                w.arr = arr[s]; w.dep = arr[s] - wsec;
                rev.add(w);
                Collections.reverse(rev);
                outEnd[0] = best;
                return rev;
            } else return null;
        }
        return null;
    }

    // ---- the plan ----

    static String enc(double[][] pts) {
        StringBuilder sb = new StringBuilder();
        long pla = 0, plo = 0;
        for (double[] p : pts) {
            long la = Math.round(p[0] * 1e5), lo = Math.round(p[1] * 1e5);
            put(sb, la - pla); put(sb, lo - plo); pla = la; plo = lo;
        }
        return sb.toString();
    }

    static void put(StringBuilder sb, long v) {
        long x = v < 0 ? ~(v << 1) : (v << 1);
        while (x >= 0x20) { sb.append((char) ((0x20 | (x & 0x1f)) + 63)); x >>= 5; }
        sb.append((char) (x + 63));
    }

    static String plan(String in, Kav kav) {
        try {
            return plan0(new JSONObject(in), kav);
        } catch (Throwable e) {
            kav.log("offline planner failed: " + e);
            return "null";
        }
    }

    static String plan0(JSONObject q, Kav kav) throws Exception {
        Timetable t = timetable(kav.context(), kav);
        JSONArray f = q.getJSONArray("from"), g = q.getJSONArray("to");
        double[] pf = {f.getDouble(0), f.getDouble(1)}, pt = {g.getDouble(0), g.getDouble(1)};
        long at = q.optLong("at", 0);
        long nowS = System.currentTimeMillis() / 1000;
        if (at <= 0) at = nowS;
        boolean arrive = "a".equals(q.optString("way", "d"));
        String settings = q.optString("settings", "nnnn");
        char pace = settings.length() > 0 ? settings.charAt(0) : 'n';
        double speed = pace == 's' ? 1.0 : pace == 'f' ? 1.6 : 1.2;
        // the search's own start and end: backwards, they are swapped
        double[] sa = arrive ? pt : pf, sb = arrive ? pf : pt;
        long lo = arrive ? at - WINDOW : at, hi = arrive ? at : at + WINDOW;
        Conns c = build(t, lo, hi, arrive);
        int[] os = near(t, sa[0], sa[1], FIRST_LAST_M), ds = near(t, sb[0], sb[1], FIRST_LAST_M);
        if (os.length == 0 || ds.length == 0) return "null";
        int[] ow = new int[os.length], dw = new int[ds.length];
        for (int i = 0; i < os.length; i++) ow[i] = (int) (metres(sa[0], sa[1], t.lat[os[i]], t.lon[os[i]]) * DETOUR / speed);
        for (int i = 0; i < ds.length; i++) dw[i] = (int) (metres(sb[0], sb[1], t.lat[ds[i]], t.lon[ds[i]]) * DETOUR / speed);
        int start = 0;
        List<List<Leg>> found = new ArrayList<>();
        int[] end = new int[1];
        int lastEnd = Integer.MAX_VALUE;
        for (int round = 0; round < MAX_ALT; round++) {
            List<Leg> j = scan(t, c, os, ow, ds, dw, start, sa, sb, speed, end);
            if (j == null) break;
            // the first ride, to start the next search just after it
            Leg firstRide = null; long walkBefore = 0;
            for (Leg l : j) { if (l.ride) { firstRide = l; break; } walkBefore += l.arr - l.dep; }
            if (firstRide == null) break;
            if (end[0] < lastEnd) { found.add(j); lastEnd = end[0]; }
            start = (int) (firstRide.dep - walkBefore + 61);
        }
        if (found.isEmpty()) return "null";
        JSONObject stops = new JSONObject(), lines = new JSONObject(), agencies = new JSONObject();
        List<JSONObject> routes = new ArrayList<>();
        for (List<Leg> j : found) {
            // search seconds to real time, and the legs turned round for a search made backwards
            List<Leg> real = new ArrayList<>();
            for (Leg l : j) {
                Leg r = new Leg(); r.ride = l.ride; r.k0 = l.k0; r.k1 = l.k1; r.key = l.key;
                if (arrive) {
                    r.fla = l.tla; r.flo = l.tlo; r.tla = l.fla; r.tlo = l.flo; r.dep = hi - l.arr; r.arr = hi - l.dep;
                } else {
                    r.fla = l.fla; r.flo = l.flo; r.tla = l.tla; r.tlo = l.tlo; r.dep = lo + l.dep; r.arr = lo + l.arr;
                }
                real.add(r);
            }
            if (arrive) Collections.reverse(real);
            JSONArray legs = new JSONArray();
            for (Leg l : real) {
                if (!l.ride) {
                    int m = (int) metres(l.fla, l.flo, l.tla, l.tlo);
                    legs.put(new JSONObject().put("k", "w").put("dep", l.dep).put("arr", l.arr).put("m", m)
                        .put("shape", enc(new double[][] {{l.fla, l.flo}, {l.tla, l.tlo}})));
                    continue;
                }
                int a = arrive ? l.k1 : l.k0, b = (arrive ? l.k0 : l.k1) + 1;
                int trip = tripOf(t, a);
                int route = t.tripRoute[trip];
                JSONArray calls = new JSONArray();
                double[][] pts = new double[b - a + 1][];
                for (int k = a; k <= b; k++) {
                    int s = t.stStop[k];
                    String id = String.valueOf(t.code[s]);
                    if (!stops.has(id)) stops.put(id, new JSONArray().put(id).put(t.name[s]).put(t.lat[s]).put(t.lon[s]));
                    calls.put(id);
                    pts[k - a] = new double[] {t.lat[s], t.lon[s]};
                }
                int ag = t.rAgency[route];
                String agId = String.valueOf(ag);
                agencies.put(agId, ag >= 0 && ag < t.agency.length ? t.agency[ag] : "");
                String rid = String.valueOf(route);
                String head = t.name[t.stStop[t.tripStart[trip + 1] - 1]];
                if (!lines.has(rid)) lines.put(rid, new JSONArray().put(t.rShort[route]).put(head).put("").put(t.name[t.stStop[t.tripStart[trip]]]).put("")
                    .put(ag).put(t.rType[route]).put(t.rLong[route]));
                legs.put(new JSONObject().put("k", "r").put("line", rid).put("trip", trip + "-" + (l.key & 3) + "-" + (l.dep / 86_400)).put("dep", l.dep).put("arr", l.arr)
                    .put("sdep", l.dep).put("head", head).put("stops", calls).put("shape", enc(pts)));
            }
            routes.add(new JSONObject().put("dep", real.get(0).dep).put("arr", real.get(real.size() - 1).arr).put("legs", legs));
        }
        Collections.sort(routes, (x, y) -> Long.compare(x.optLong("dep"), y.optLong("dep")));
        JSONArray it = new JSONArray();
        for (JSONObject r : routes) it.put(r);
        return new JSONObject().put("it", it).put("stops", stops).put("lines", lines).put("agencies", agencies).put("errors", new JSONArray()).toString();
    }

    static int tripOf(Timetable t, int stopTime) {
        int lo = 0, hi = t.tripRoute.length - 1;
        while (lo < hi) { int mid = (lo + hi + 1) >>> 1; if (t.tripStart[mid] <= stopTime) lo = mid; else hi = mid - 1; }
        return lo;
    }
}
