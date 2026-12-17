package il.kavext.railestimate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

final class Estimator {
    // Envelope, not an estimated or speed-limit value. Conservative extra allowance for timing and point error.
    static final double MAX_METRES_PER_SEC=60, MARGIN_METRES=450;
    static final long MAX_POINT_AGE=120, MAX_INTERVAL_AGE=180;
    enum Kind { INTERVAL, LAST_REPORTED, UNKNOWN }
    static final class Result {
        final Kind kind; final Report point; final Stop from,to; final String reason;
        Result(Kind k,Report p,Stop a,Stop b,String r){kind=k;point=p;from=a;to=b;reason=r;}
        static Result unknown(String why){return new Result(Kind.UNKNOWN,null,null,null,why);}
    }
    static final class Report {
        final String run,serviceDay,snapshot;
        final int route;
        final long start,at;
        final double lat,lon,kmh;
        Report(String run,String serviceDay,String snapshot,int route,long start,long at,double lat,double lon,double kmh){
            this.run=run;this.serviceDay=serviceDay;this.snapshot=snapshot;this.route=route;
            this.start=start;this.at=at;this.lat=lat;this.lon=lon;this.kmh=kmh;
        }
    }
    static final class Stop {
        final int index;final String name;final String code;final long arrival,departure;final double lat,lon;
        Stop(int i,String name,String code,long a,long d,double lat,double lon){index=i;this.name=name;this.code=code;arrival=a;departure=d;this.lat=lat;this.lon=lon;}
    }
    private static final class Projection {
        final int segment; final double fraction;
        Projection(int s,double f){segment=s;fraction=f;}
    }
    static long epoch(String s){
        try{return OffsetDateTime.parse(s).toEpochSecond();}catch(RuntimeException e){return 0;}
    }
    private static boolean area(double lat,double lon){ return Double.isFinite(lat)&& Double.isFinite(lon)&&lat>=29&&lat<=34&&lon>=33&&lon<=36.5; }
    static double distance(double lat,double lon,double a,double b){
        double dy=Math.toRadians(a-lat),dx=Math.toRadians(b-lon);
        double h=Math.pow(Math.sin(dy/2),2)+Math.cos(Math.toRadians(lat))*Math.cos(Math.toRadians(a))*Math.pow(Math.sin(dx/2),2);
        return 12_742_000*Math.asin(Math.sqrt(Math.max(0,Math.min(1,h))));
    }
    static List<Report> reports(JSONArray data,String number,long now){
        List<Report> out=new ArrayList<>();
        if(!number.matches("[0-9]{1,6}"))return out;
        for(int i=0;i<data.length();i++){
            JSONObject o=data.optJSONObject(i);
            if(o==null||o.optInt("siri_route__operator_ref")!=2||!number.equals(o.optString("siri_ride__vehicle_ref")))continue;
            String run=o.optString("siri_ride__journey_ref"),snap=o.optString("siri_snapshot__snapshot_id");
            int route=o.optInt("siri_route__line_ref");
            long at=epoch(o.optString("recorded_at_time")),start=epoch(o.optString("siri_ride__scheduled_start_time"));
            double lat=o.optDouble("lat"),lon=o.optDouble("lon");
            if(route<=0||!run.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}-"+number)||snap.isEmpty()||at<now-420||at>now||start<=0||!area(lat,lon))continue;
            out.add(new Report(run,run.substring(0,10),snap,route,start,at,lat,lon,o.optDouble("velocity")));
        }
        out.sort(Comparator.comparingLong((Report p)->p.at).reversed());return out;
    }
    static boolean same(Report a,Report b){return a.run.equals(b.run)&&a.route==b.route&&a.start==b.start;}
    static List<Stop> route(JSONArray data,Report r){
        Map<Long,List<Stop>> trips=new LinkedHashMap<>();
        for(int i=0;i<data.length();i++){
            JSONObject o=data.optJSONObject(i);
            if(o==null||o.optInt("gtfs_route__operator_ref")!=2||o.optInt("gtfs_route__route_type")!=2||
                    o.optInt("gtfs_route__line_ref")!=r.route||!r.serviceDay.equals(o.optString("gtfs_route__date")))continue;
            long ride=o.optLong("gtfs_ride_id");int order=o.optInt("stop_sequence");
            if(ride<=0||order<=0)continue;
            List<Stop> stops=trips.computeIfAbsent(ride,k->new ArrayList<>());
            double lat=o.optDouble("gtfs_stop__lat"),lon=o.optDouble("gtfs_stop__lon");
            long at=epoch(o.optString("arrival_time")),dep=epoch(o.optString("departure_time"));
            stops.add(new Stop(order,o.optString("gtfs_stop__name"),o.optString("gtfs_stop__code"),at,dep,lat,lon));
        }
        List<Stop> match=null;
        for(List<Stop> rows:trips.values()){
            rows.sort(Comparator.comparingInt(x->x.index));
            if(rows.isEmpty()||rows.get(0).index!=1||rows.get(0).departure!=r.start)continue;
            if(match!=null)return List.of(); // scheduled identity ambiguous
            Stop prev=null;
            for(Stop row:rows){
                if(row.name.isEmpty()||row.code.isEmpty()||!area(row.lat,row.lon)||row.departure<row.arrival||row.arrival<=0||
                   prev!=null&&(row.index!=prev.index+1||row.arrival<prev.departure||row.code.equals(prev.code)))return List.of();
                prev=row;
            }
            match=rows;
        }
        return match==null||match.size()<2?List.of():match;
    }
    // GTFS supplies stations, not track geometry. The chord is only a rejection/corroboration test, never a snapped fix.
    private static Projection projection(Report r,List<Stop> stops){
        int best=-1;double bestScore=Double.POSITIVE_INFINITY,second=Double.POSITIVE_INFINITY,bestF=0;
        for(int i=0;i+1<stops.size();i++){
            Stop a=stops.get(i),b=stops.get(i+1);
            if(r.at<a.departure-600||r.at>b.arrival+1800)continue;
            double sy=111_195,sx=sy*Math.cos(Math.toRadians(a.lat));
            double x=(r.lon-a.lon)*sx,y=(r.lat-a.lat)*sy,vx=(b.lon-a.lon)*sx,vy=(b.lat-a.lat)*sy;
            double length2=vx*vx+vy*vy, length=Math.sqrt(length2);
            if(length<150)continue;
            double f=(x*vx+y*vy)/length2;
            if(f<0.05||f>0.95)continue;
            double distance=Math.hypot(x-f*vx,y-f*vy);
            if(distance>Math.min(950,Math.max(120,length*.18)))continue;
            if(distance<bestScore){second=bestScore;bestScore=distance;best=i;bestF=f;}
            else if(distance<second)second=distance;
        }
        return best<0||second-bestScore<275?null:new Projection(best,bestF);
    }
    private static boolean step(Report older,Projection a,Report newer,Projection b){
        long dt=newer.at-older.at; if(dt<25||dt>150)return false;
        double d=distance(older.lat,older.lon,newer.lat,newer.lon);
        if(d<45||d>MAX_METRES_PER_SEC*dt+65)return false;
        return b.segment==a.segment&&b.fraction>a.fraction||b.segment==a.segment+1;
    }
    static Result estimate(List<Report> rows,List<Stop> stops,long now){
        if(rows.isEmpty())return Result.unknown("reports");
        if(stops.size()<2)return Result.unknown("route");
        Report latest=rows.get(0);
        List<Report> unique=new ArrayList<>();Map<String,Report> snapshots=new LinkedHashMap<>();long previous=Long.MAX_VALUE;
        for(Report row:rows){
            if(!same(latest,row))return Result.unknown("ambiguous");
            Report seen=snapshots.putIfAbsent(row.snapshot,row);
            if(seen!=null&&Math.abs(seen.at-row.at)<=10&&distance(seen.lat,seen.lon,row.lat,row.lon)>150)return Result.unknown("quality");
            if(row.at<previous&&row.at<=now&&seen==null){unique.add(row);previous=row.at;}
        }
        if(unique.size()<3)return Result.unknown("history");
        for(int i=0;i+2<unique.size();i++){
            Report p=unique.get(i),q=unique.get(i+1),r=unique.get(i+2);
            if(now-p.at>MAX_INTERVAL_AGE)break;
            Projection a=projection(r,stops),b=projection(q,stops),c=projection(p,stops);
            if(a==null||b==null||c==null||!step(r,a,q,b)||!step(q,b,p,c))continue;
            Stop from=stops.get(c.segment),to=stops.get(c.segment+1);
            // A train travelling even at this deliberately high bound could not have reached either station yet.
            // Valid only on the inferred scheduled segment, not proof that the train is on that particular track.
            double reach=MAX_METRES_PER_SEC*Math.max(0,now-p.at)+MARGIN_METRES;
            boolean noConflictingNewer=true;
            for(int k=0;k<i;k++){
                Projection newReport=projection(unique.get(k),stops);
                if(newReport==null||newReport.segment!=c.segment){noConflictingNewer=false;break;}
            }
            if(noConflictingNewer&&distance(p.lat,p.lon,from.lat,from.lon)>reach&&distance(p.lat,p.lon,to.lat,to.lon)>reach)
                return new Result(Kind.INTERVAL,p,from,to,"");
            if(i==0&&now-p.at<=MAX_POINT_AGE)return new Result(Kind.LAST_REPORTED,p,from,to,"");
        }
        Report a=unique.get(0), b=unique.get(1), c=unique.get(2);
        boolean frozen=a.at-c.at>=60&&a.kmh>=8&&b.kmh>=8&&c.kmh>=8&&
            distance(a.lat,a.lon,b.lat,b.lon)<15&&distance(a.lat,a.lon,c.lat,c.lon)<15;
        return Result.unknown(frozen?"frozen":"quality");
    }
}
