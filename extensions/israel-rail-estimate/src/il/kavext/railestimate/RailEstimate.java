package il.kavext.railestimate;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

public final class RailEstimate implements KavExtension {
    private static final String BASE="https://open-bus-stride-api.hasadna.org.il";
    private static final int MAX_STOPS=300;
    private static final DateTimeFormatter CLOCK=DateTimeFormatter.ofPattern("HH:mm",Locale.ROOT).withZone(ZoneId.of("Asia/Jerusalem"));
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService worker=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"RailEstimate");t.setDaemon(true);return t;});
    private Kav kav; private boolean he; private long lastNetwork=-30_000;
    @Override public void start(Kav host){
        kav=host;he="he".equals(host.locale());
        kav.part("live.header","after",(c,about)->{
            LinearLayout row=new LinearLayout(c);row.setLayoutDirection(he?View.LAYOUT_DIRECTION_RTL:View.LAYOUT_DIRECTION_LTR);
            row.setPadding(dp(c,16),0,dp(c,16),dp(c,6));
            row.addView(kav.ui().chip(c,t("Israel Railways","רכבת ישראל"),false,
                ()->kav.ui().sheet(c,t("Israel Railways (Test extension)","רכבת ישראל (תוסף בדיקה)"),new RailView(c))));return row;
        });
    }
    private String t(String en,String heb){return he?heb:en;}
    private static int dp(Context c,int value){return Math.round(c.getResources().getDisplayMetrics().density*value);}
    private static long now(){return System.currentTimeMillis()/1000L;}
    private final class RailView extends ScrollView {
        final LinearLayout body;
        final EditText input;
        final TextView title,detail;
        final View search;
        List<Estimator.Report> reports=List.of(); List<Estimator.Stop> stops=List.of();
        boolean loaded,loading;String number;
        private final Runnable age=new Runnable(){@Override public void run(){
            if(!visible())return;
            if(loaded)show();main.postDelayed(this,15_000L);
        }};
        RailView(Context c){
            super(c);setLayoutDirection(he?View.LAYOUT_DIRECTION_RTL:View.LAYOUT_DIRECTION_LTR);
            body=new LinearLayout(c);body.setOrientation(LinearLayout.VERTICAL);addView(body);
            text(t("Look up a train by its public train number.","חיפוש לפי מספר הרכבת הציבורי."));
            input=new EditText(c);input.setSingleLine();input.setTextDirection(View.TEXT_DIRECTION_LTR);
            input.setInputType(InputType.TYPE_CLASS_NUMBER);input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
            input.setHint(t("Train number","מספר רכבת")); input.setTextColor(kav.ui().color("text"));
            input.setHintTextColor(kav.ui().color("textSecondary"));body.addView(input);
            search=kav.ui().button(c,t("Find or refresh train","חיפוש או רענון רכבת"),true,this::lookup);body.addView(search);
            title=text("");title.setTypeface(null,android.graphics.Typeface.BOLD);detail=text("");
            text(t("Sources: train reports and the published station timetable via Open Bus Stride. No phone location.","המקורות: דיווחי רכבות ולוח התחנות דרך Open Bus Stride. ללא מיקום הטלפון."));
        }
        TextView text(String s){TextView v=new TextView(getContext());v.setText(s);v.setTextSize(15);
            v.setTextColor(kav.ui().color("text"));v.setPadding(0,dp(getContext(),5),0,dp(getContext(),8));body.addView(v);return v;}
        boolean visible(){return isAttachedToWindow()&&getWindowVisibility()==View.VISIBLE&&isShown();}
        @Override protected void onAttachedToWindow(){super.onAttachedToWindow();main.post(age);}
        @Override protected void onDetachedFromWindow(){main.removeCallbacks(age);super.onDetachedFromWindow();}
        @Override protected void onWindowVisibilityChanged(int visibility){super.onWindowVisibilityChanged(visibility);
            main.removeCallbacks(age);if(visibility==View.VISIBLE&&isAttachedToWindow())main.post(age);}
        void lookup(){
            if(loading||!visible())return;
            String n=input.getText().toString().trim();
            if(!n.matches("[0-9]{1,6}")){input.setError(t("Enter a train number.","יש להזין מספר רכבת."));return;}
            long elapsed=SystemClock.elapsedRealtime();
            if(elapsed-lastNetwork<30_000){
                android.widget.Toast.makeText(getContext(),t("Wait 30 seconds between lookups.","יש להמתין 30 שניות בין חיפושים."),android.widget.Toast.LENGTH_SHORT).show();return;
            }
            lastNetwork=elapsed;number=n;loaded=false;loading=true;search.setEnabled(false);input.setEnabled(false);
            title.setText(t("Looking up the train…","מחפש את הרכבת…"));detail.setText("");
            worker.execute(()->{
                try{
                    long at=now();
                    String since=URLEncoder.encode(Instant.ofEpochSecond(at-420).toString(),"UTF-8");
                    List<Estimator.Report> found=Estimator.reports(get("/siri_vehicle_locations/list?siri_routes__operator_ref=2&siri_ride__vehicle_ref="+n+
                        "&recorded_at_time_from="+since+"&order_by=recorded_at_time%20desc&limit=25"),n,at);
                    List<Estimator.Stop> matched=List.of();
                    if(!found.isEmpty()){
                        Estimator.Report r=found.get(0);boolean ambiguous=false;
                        for(Estimator.Report x:found)if(!Estimator.same(r,x)){ambiguous=true;break;}
                        if(!ambiguous){
                            JSONArray table=get("/gtfs_ride_stops/list?gtfs_route__operator_refs=2&gtfs_route__line_refs="+r.route+
                                "&gtfs_route__date_from="+r.serviceDay+"&gtfs_route__date_to="+r.serviceDay+
                                "&arrival_time_from="+stamp(r.start-60)+"&arrival_time_to="+stamp(r.start+8*3600)+"&limit="+MAX_STOPS);
                            if(table.length()<MAX_STOPS)matched=Estimator.route(table,r);
                        }
                    }
                    List<Estimator.Stop> result=matched;
                    main.post(()->{if(!isAttachedToWindow())return;reports=found;stops=result;loading=false;loaded=true;
                        search.setEnabled(true);input.setEnabled(true);show();});
                }catch(Exception ignored){main.post(()->{if(!isAttachedToWindow())return;loading=false;search.setEnabled(true);input.setEnabled(true);
                    title.setText(t("No reliable estimate","אין אומדן אמין"));detail.setText(t("The public data service did not respond. Try again in a moment.","מקור המידע הציבורי לא ענה. אפשר לנסות שוב בעוד רגע."));});}
            });
        }
        void show(){
            Estimator.Result r=Estimator.estimate(reports,stops,now());
            if(r.kind==Estimator.Kind.UNKNOWN){
                title.setText(t("No reliable estimate", "אין אומדן אמין"));
                if("reports".equals(r.reason))detail.setText(t("No recent report for train ","אין דיווח אחרון לרכבת ")+number+".");
                else if("route".equals(r.reason)||"ambiguous".equals(r.reason))detail.setText(t("The reports could not be matched to one scheduled journey.","לא נמצאה התאמה בין הדיווחים לנסיעה אחת בלוח הזמנים."));
                else if("frozen".equals(r.reason))detail.setText(t("New reports arrived, but the point did not change. No position is shown.","התקבלו דיווחים חדשים, אבל הנקודה חזרה ללא שינוי. לא מוצג מיקום."));
                else detail.setText(t("The reports are too old, inconsistent, or don't show enough movement.","הדיווחים ישנים, לא עקביים או לא מראים מספיק התקדמות."));
                return;
            }
            String time=CLOCK.format(Instant.ofEpochSecond(r.point.at));
            String pair=t("Between ","בין ")+r.from.name+t(" and "," לבין ")+r.to.name;
            if(r.kind==Estimator.Kind.INTERVAL){
                title.setText(pair);
                detail.setText(t("Estimated interval, not a live point. Latest usable report: ","טווח משוער, לא נקודה חיה. הדיווח האחרון ששימש לאומדן: ")+time+".");
                return;
            }
            title.setText(t("Last reported position at ","מיקום שדווח לאחרונה ב־")+time);
            detail.setText(pair+"\n"+String.format(Locale.ROOT,"%.4f, %.4f",r.point.lat,r.point.lon)+"\n"+
                t("This is where the train reported from, not where it is now.","זו הנקודה שממנה הרכבת דיווחה, לא המיקום שלה עכשיו."));
        }
    }
    private static String stamp(long epoch)throws Exception{
        return URLEncoder.encode(Instant.ofEpochSecond(epoch).toString(),"UTF-8");
    }
    private static JSONArray get(String path)throws Exception{
        HttpURLConnection c=(HttpURLConnection)new URL(BASE+path).openConnection();
        c.setInstanceFollowRedirects(false);c.setConnectTimeout(4000);c.setReadTimeout(6500);c.setRequestProperty("Accept","application/json");
        try{
            if(c.getResponseCode()!=200)throw new java.io.IOException("Open Bus Stride unavailable");
            try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                byte[] buffer=new byte[4096];int n;while((n=in.read(buffer))!=-1){
                    if(out.size()+n>1_048_576)throw new java.io.IOException("Oversized response");out.write(buffer,0,n);
                }
                return new JSONArray(new String(out.toByteArray(),StandardCharsets.UTF_8));
            }
        }finally{c.disconnect();}
    }
}
