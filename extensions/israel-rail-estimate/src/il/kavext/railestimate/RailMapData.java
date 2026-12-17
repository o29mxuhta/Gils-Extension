package il.kavext.railestimate;

import java.util.*;
import java.time.Instant;
import java.time.ZoneId;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Joins the public Ministry feed and timetable without ever treating a timetable as an observation. */
final class RailMapData {
    static final int TIMETABLE_LIMIT = 2500, FALLBACK_LIMIT = 1200, REPORT_LIMIT = 1200;
    private static final long WINDOW_AFTER = 900;
    private static final ZoneId ISRAEL = ZoneId.of("Asia/Jerusalem");
    static String stamp(long sec) { return Instant.ofEpochSecond(sec).toString().replace(":","%3A"); }
    static String timetablePath(long now, boolean narrow) {
        long center=now-Math.floorMod(now,60), from=center-(narrow?45:180)*60, to=center+45*60;
        String fromDay=Instant.ofEpochSecond(from).atZone(ISRAEL).toLocalDate().toString();
        String toDay=Instant.ofEpochSecond(to).atZone(ISRAEL).toLocalDate().toString();
        return "/gtfs_ride_stops/list?gtfs_route__operator_refs=2&gtfs_route__route_type=2"
            +"&gtfs_route__date_from="+fromDay+"&gtfs_route__date_to="+toDay
            +"&arrival_time_from="+stamp(from)+"&arrival_time_to="+stamp(to)
            +"&limit="+(narrow?FALLBACK_LIMIT:TIMETABLE_LIMIT);
    }
    static String reportsPath(long now) {
        return "/siri_vehicle_locations/list?siri_routes__operator_ref=2&recorded_at_time_from="+stamp(now-420)
            +"&recorded_at_time_to="+stamp(now)+"&order_by=recorded_at_time%20desc&limit="+REPORT_LIMIT;
    }


    private static final class Stop {
        final int order, route, code;
        final long arrival, departure;
        final double lat, lon;
        final String day, name;
        Stop(JSONObject o) {
            order=o.optInt("stop_sequence",-1); route=o.optInt("gtfs_route__line_ref"); code=o.optInt("gtfs_stop__code");
            arrival=Estimator.epoch(o.optString("arrival_time")); departure=Estimator.epoch(o.optString("departure_time"));
            lat=o.optDouble("gtfs_stop__lat"); lon=o.optDouble("gtfs_stop__lon");
            day=o.optString("gtfs_route__date");
            String label=o.optString("gtfs_stop__name", "").trim(); name=label.length()<=110?label:label.substring(0,110);
        }
        boolean ok(){return order>0 && route>0 && code>0 && arrival>0 && departure>=arrival && !name.isEmpty()
            && day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && area(lat,lon);}
        String key(){return key(day,route,departure);}
        static String key(String day,int route,long start){return day+":"+route+":"+start;}
        Estimator.Stop estimateStop(){return new Estimator.Stop(order,name,Integer.toString(code),arrival,departure,lat,lon);}
    }
    private static final class Numbering {
        final String number; final long expires;
        Numbering(String n,long e){number=n;expires=e;}
    }
    private static boolean area(double lat,double lon){return lat>=29 && lat<=34 && lon>=33 && lon<=36.5;}
    private static JSONArray point(double lat,double lon)throws JSONException {return new JSONArray().put(lat).put(lon);}

    static JSONObject snapshot(JSONArray table, JSONArray feed, long now, boolean timetableAvailable,
                               boolean reportsAvailable)throws JSONException {
        // At the cap, the query may be incomplete. Do not publish partial identity or a false empty map.
        timetableAvailable &= table.length()<TIMETABLE_LIMIT;
        reportsAvailable &= feed.length()<REPORT_LIMIT;
        Map<Long,TreeMap<Integer,Stop>> byTrip=new LinkedHashMap<>();
        Set<Long> unsound=new HashSet<>();
        if(timetableAvailable)for(int i=0;i<table.length();i++) {
            JSONObject o=table.optJSONObject(i);
            if(o==null || o.optInt("gtfs_route__operator_ref")!=2 || o.optInt("gtfs_route__route_type")!=2) continue;
            long id=o.optLong("gtfs_ride_id"); if(id<=0)continue;
            Stop s=new Stop(o);
            if(!s.ok()){unsound.add(id);continue;}
            TreeMap<Integer,Stop> ordered=byTrip.computeIfAbsent(id,k->new TreeMap<>());
            Stop existing=ordered.putIfAbsent(s.order,s);
            if(existing!=null)unsound.add(id);
        }
        Map<String,List<Long>> identity=new HashMap<>();
        for(Iterator<Map.Entry<Long,TreeMap<Integer,Stop>>> it=byTrip.entrySet().iterator();it.hasNext();){
            Map.Entry<Long,TreeMap<Integer,Stop>> item=it.next();
            Collection<Stop> stops=item.getValue().values();
            Stop first=item.getValue().firstEntry().getValue(),last=null; boolean valid=!unsound.contains(item.getKey());
            for(Stop s:stops){
                if(s.route!=first.route || !s.day.equals(first.day) || (last!=null && (s.order!=last.order+1 || s.arrival<last.departure || s.code==last.code)))valid=false;
                last=s;
            }
            if(!valid || stops.size()<2){it.remove();continue;}
            if(first.order==1)identity.computeIfAbsent(first.key(),k->new ArrayList<>()).add(item.getKey());
        }
        Set<String> numbers=new TreeSet<>();
        if(reportsAvailable)for(int i=0;i<feed.length();i++){
            JSONObject o=feed.optJSONObject(i);if(o==null||o.optInt("siri_route__operator_ref")!=2)continue;
            String n=o.optString("siri_ride__vehicle_ref", "");if(n.matches("[0-9]{1,6}"))numbers.add(n);
        }
        Map<Long,List<Estimator.Report>> joined=new HashMap<>(); Set<Long> ambiguous=new HashSet<>();
        for(String n:numbers){
            List<Estimator.Report> reports=Estimator.reports(feed,n,now);
            if(reports.isEmpty())continue;
            Estimator.Report latest=reports.get(0);
            if(latest.start>now || reports.stream().anyMatch(r->!Estimator.same(latest,r))) continue;
            List<Long> ids=identity.get(Stop.key(latest.serviceDay,latest.route,latest.start));
            if(ids==null||ids.size()!=1)continue;
            long id=ids.get(0);
            if(joined.putIfAbsent(id,reports)!=null)ambiguous.add(id);
        }
        Map<Long,Numbering> labels=new HashMap<>();
        JSONArray observed=new JSONArray(),scheduled=new JSONArray(),stations=new JSONArray(),links=new JSONArray();
        for(Map.Entry<Long,List<Estimator.Report>> entry:joined.entrySet()){
            long ride=entry.getKey(); if(ambiguous.contains(ride))continue;
            List<Estimator.Report> reports=entry.getValue(); Estimator.Report latest=reports.get(0);
            String n=latest.run.substring(11);
            labels.put(ride,new Numbering(n,latest.at+420));
            List<Estimator.Stop> path=new ArrayList<>();for(Stop s:byTrip.get(ride).values())path.add(s.estimateStop());
            Estimator.Result estimate=Estimator.estimate(reports,path,now);
            // A passing interval estimate also has a usable last report. Keep the two approved map categories:
            // show that actual old point as a dot, never a projected position or inferred midpoint.
            if(estimate.kind==Estimator.Kind.UNKNOWN || now-estimate.point.at>=Estimator.MAX_POINT_AGE)continue;
            Estimator.Report p=estimate.point;
            observed.put(new JSONObject().put("id","r"+ride).put("ride",ride).put("kind","report").put("number",n)
                .put("at",p.at).put("end",p.at+Estimator.MAX_POINT_AGE).put("point",point(p.lat,p.lon)));
        }
        Set<Integer> seenStops=new HashSet<>();Set<String> seenLinks=new HashSet<>();
        for(Map.Entry<Long,TreeMap<Integer,Stop>> trip:byTrip.entrySet()){
            long ride=trip.getKey(); Numbering label=labels.get(ride); Stop last=null;
            for(Stop s:trip.getValue().values()){
                if(seenStops.add(s.code)) stations.put(point(s.lat,s.lon));
                if(last!=null){
                    int c1=Math.min(last.code,s.code),c2=Math.max(last.code,s.code);
                    if(seenLinks.add(c1+":"+c2) && Estimator.distance(last.lat,last.lon,s.lat,s.lon)<25_000)
                        links.put(new JSONArray().put(point(last.lat,last.lon)).put(point(s.lat,s.lon)));
                    if(last.departure<=now+WINDOW_AFTER && last.departure<s.arrival && s.arrival>now){
                        JSONObject interval=new JSONObject().put("id","s"+ride+":"+s.order).put("ride",ride).put("kind","schedule")
                            .put("start",last.departure).put("end",s.arrival).put("from",last.name).put("to",s.name)
                            .put("a",point(last.lat,last.lon)).put("b",point(s.lat,s.lon));
                        if(label!=null)interval.put("number",label.number).put("numberEnd",label.expires);
                        scheduled.put(interval);
                    }
                }
                last=s;
            }
        }
        return new JSONObject().put("reportsOk",reportsAvailable).put("timetableOk",timetableAvailable)
            .put("at",now).put("until",now+WINDOW_AFTER).put("reports",observed).put("schedule",scheduled)
            .put("stations",stations).put("links",links);
    }
}
