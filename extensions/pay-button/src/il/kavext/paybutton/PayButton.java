package il.kavext.paybutton;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import org.json.JSONObject;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// Takes over Kav's "pay" action (every Pay button: the trip page, each ride, Home, the trip notification), so they show
// and open the payment app chosen in this extension's settings: Rav-Pass (HopOn), egg, or Zuzu (the IDF's app).
// Rav-Pass and egg open on their pay screen for the ride (bus, train or light rail), pinned to the app so the link can
// never land in a browser; if that fails, the app as its launcher icon opens it. Zuzu has no pay link: its app when
// installed, else its website. Opens the app only: no ticket is read, nothing is sent anywhere.
// Pay links and packages are those of Kav's own Rav-Pass and egg support (ui/RavPass.kt in the fork), Zuzu's those of
// the Soldiers extension (yair-654/yairs-kav-extensions, GPL-3.0), which the fork's Zuzu option was adapted from.
public class PayButton implements KavExtension {
    private static final String RAVPASS_PKG = "co.hopon.client";
    private static final String RAVPASS_HOST = "app.ravpass.co.il";
    private static final String EGG_PKG = "com.egged.egg";
    private static final String EGG_HOST = "egg.hopon.co";
    private static final String ZUZU_PKG = "il.idf.zuzu";
    private static final String ZUZU_WEB = "https://zuzu.prat.idf.il";

    private Kav kav;
    private volatile String app = "ravpass";

    @Override public void start(Kav kav) {
        this.kav = kav;
        read(kav.settings());
        kav.onSettings(this::read);
        kav.action("pay", (activity, args) -> pay(activity, args));
        kav.log("pay button ready");
    }

    private void read(String json) {
        try {
            JSONObject s = new JSONObject(json == null || json.equals("null") ? "{}" : json);
            String a = s.optString("app", "ravpass");
            app = a.equals("egg") || a.equals("zuzu") ? a : "ravpass";
        } catch (Exception ignored) { }
    }

    // args: {} for the bus's scanner, {"section": "train" | "lightrail"} for another section, or the ride's own JSON
    // (it has "section"). True when something opened; false hands the tap to Kav's own handling.
    private boolean pay(Context ctx, String args) {
        String section = "bus";
        try {
            section = new JSONObject(args == null || args.isEmpty() ? "{}" : args).optString("section", "bus");
        } catch (Exception ignored) { }
        if (!section.equals("train") && !section.equals("lightrail") && !section.equals("bus")) section = null;
        String a = app;
        if (a.equals("zuzu")) return zuzu(ctx);
        String pkg = a.equals("egg") ? EGG_PKG : RAVPASS_PKG;
        String host = a.equals("egg") ? EGG_HOST : RAVPASS_HOST;
        String link = "https://" + host + "/app_actions/pay" + (section == null ? "" : "/" + section);
        Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(pkg);
        if (launch(ctx, view)) return true;
        if (launch(ctx, new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg))) return true;
        kav.log("could not open " + pkg);
        return false;
    }

    // Zuzu is a web app for most soldiers: the installed app when there is one, else its website in the browser.
    private boolean zuzu(Context ctx) {
        try {
            Intent app = ctx.getPackageManager().getLaunchIntentForPackage(ZUZU_PKG);
            if (app != null && launch(ctx, app)) return true;
        } catch (Exception ignored) { }
        if (launch(ctx, new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(ZUZU_PKG))) return true;
        if (launch(ctx, new Intent(Intent.ACTION_VIEW, Uri.parse(ZUZU_WEB)))) return true;
        kav.log("could not open Zuzu");
        return false;
    }

    private boolean launch(Context ctx, Intent i) {
        try {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (Exception e) { // not installed, or nothing there takes it
            return false;
        }
    }
}
