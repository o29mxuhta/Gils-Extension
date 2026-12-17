package il.kavext.railestimate;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;
import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

public final class RailEstimate implements KavExtension {
    private static final String STRIDE="https://open-bus-stride-api.hasadna.org.il";
    private static final String LOCAL="https://kav-rail-map.invalid";
    private static final ExecutorService worker=Executors.newFixedThreadPool(2,r->{
        Thread t=new Thread(r,"RailMap");t.setDaemon(true);return t;
    });
    private final Handler main=new Handler(Looper.getMainLooper());
    private long lastRefresh=-30_000L;
    private JSONObject cache;
    private CompletableFuture<JSONObject> pending;
    private Kav kav;
    private boolean he;

    @Override public void start(Kav host){
        kav=host;he="he".equals(host.locale());
        kav.part("live.header","after",(c,about)->{
            LinearLayout row=new LinearLayout(c);
            row.setLayoutDirection(he?View.LAYOUT_DIRECTION_RTL:View.LAYOUT_DIRECTION_LTR);
            row.setPadding(dp(c,16),0,dp(c,16),dp(c,6));
            row.addView(kav.ui().chip(c,t("Israel Railways","רכבת ישראל"),false,
                ()->kav.ui().sheet(c,t("Israel Railways (Test extension)","רכבת ישראל (תוסף בדיקה)"),new MapPanel(c))));
            return row;
        });
    }
    private String t(String en,String heb){return he?heb:en;}
    private static int dp(Context c,int v){return Math.round(c.getResources().getDisplayMetrics().density*v);}
    private static long now(){return System.currentTimeMillis()/1000L;}
    private static String stamp(long epoch){return Instant.ofEpochSecond(epoch).toString().replace(":","%3A");}

    private final class MapPanel extends FrameLayout {
        private WebView view;
        private boolean ready, closed;
        private long generation;
        MapPanel(Context c){
            super(c); int screen=c.getResources().getDisplayMetrics().heightPixels;
            setLayoutParams(new LinearLayout.LayoutParams(-1, Math.min(dp(c,740),Math.round(screen*.74f))));
            view=new WebView(c);
            WebSettings s=view.getSettings();
            s.setJavaScriptEnabled(true);s.setBlockNetworkLoads(true);s.setAllowContentAccess(false);s.setAllowFileAccess(false);
            s.setGeolocationEnabled(false);s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);s.setDomStorageEnabled(false);
            s.setSupportMultipleWindows(false);s.setJavaScriptCanOpenWindowsAutomatically(false);
            view.setVerticalScrollBarEnabled(true);view.setBackgroundColor(kav.ui().color("surface"));
            view.setWebViewClient(new WebViewClient(){
                @Override public boolean shouldOverrideUrlLoading(WebView web, WebResourceRequest request){
                    if(request.isForMainFrame() && request.hasGesture() && (LOCAL+"/refresh").equals(request.getUrl().toString())) refresh(false);
                    return true;
                }
                @Override public void onPageFinished(WebView web,String url){
                    if(closed || ready || web!=view)return;
                    ready=true; js("window.kavRail.language("+(he?"true":"false")+")");
                    if(cache!=null) show(cache);
                    refresh(true);
                }
            });
            addView(view,new FrameLayout.LayoutParams(-1,-1));
            view.loadDataWithBaseURL(LOCAL+"/", RailPage.HTML,"text/html","UTF-8",null);
        }
        void js(String expr){if(!closed&&ready&&view!=null)view.evaluateJavascript(expr,null);}
        void show(JSONObject data){js("window.kavRail.snapshot(JSON.parse("+JSONObject.quote(data.toString()).replace("\u2028","\\u2028").replace("\u2029","\\u2029")+"))");}
        void refresh(boolean opening){
            if(closed || !ready)return;
            CompletableFuture<JSONObject> req=pending;
            if(req==null || req.isDone()){
                long elapsed=SystemClock.elapsedRealtime();
                if(elapsed-lastRefresh<30_000L){if(!opening)js("window.kavRail.status('wait')"); return;}
                lastRefresh=elapsed;
                long at=now();
                CompletableFuture<JSONArray> table=CompletableFuture.supplyAsync(()->call("/gtfs_ride_stops/list?gtfs_route__operator_refs=2"
                    +"&gtfs_route__route_type=2&arrival_time_from="+stamp(at-4*3600)+"&arrival_time_to="+stamp(at+1800)
                    +"&limit="+RailMapData.TIMETABLE_LIMIT,4_300_000),worker);
                CompletableFuture<JSONArray> feed=CompletableFuture.supplyAsync(()->call("/siri_vehicle_locations/list?siri_routes__operator_ref=2"
                    +"&recorded_at_time_from="+stamp(at-420)+"&recorded_at_time_to="+stamp(at)+"&order_by=recorded_at_time%20desc"
                    +"&limit="+RailMapData.REPORT_LIMIT,1_100_000),worker);
                req=table.thenCombine(feed,(a,b)->{
                    try{return RailMapData.snapshot(a==null?new JSONArray():a,b==null?new JSONArray():b,at,a!=null,b!=null);}
                    catch(Exception ex){return null;}
                });
                pending=req;
            }
            final long ticket=++generation;
            js("window.kavRail.status('loading')");
            req.whenComplete((result,error)->main.post(()->{
                if(ticket!=generation||closed)return;
                if(result!=null){cache=result;show(result);}else js("window.kavRail.status('error')");
            }));
        }
        @Override protected void onDetachedFromWindow(){
            closed=true;ready=false;generation++;
            if(view!=null){view.stopLoading();removeView(view);view.destroy();view=null;}
            super.onDetachedFromWindow();
        }
    }
    private static JSONArray call(String path,int maxBytes){
        try{return get(path,maxBytes);}catch(Exception ignored){return null;}
    }
    private static JSONArray get(String path,int maxBytes)throws Exception{
        HttpURLConnection c=(HttpURLConnection)new URL(STRIDE+path).openConnection();
        c.setInstanceFollowRedirects(false);c.setConnectTimeout(4500);c.setReadTimeout(8500);
        c.setRequestProperty("Accept","application/json");
        try{
            if(c.getResponseCode()!=200)throw new IOException("Open Bus Stride unavailable");
            try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                byte[] buffer=new byte[8192];int n;long begin=SystemClock.elapsedRealtime();
                while((n=in.read(buffer))!=-1){
                    if(out.size()+n>maxBytes||SystemClock.elapsedRealtime()-begin>9500)throw new IOException("Response limit");
                    out.write(buffer,0,n);
                }
                return new JSONArray(new String(out.toByteArray(),StandardCharsets.UTF_8));
            }
        }finally{ c.disconnect(); }
    }
}
