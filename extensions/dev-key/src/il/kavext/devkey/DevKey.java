package il.kavext.devkey;

import org.json.JSONObject;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;

// Kav signs its requests to Kav's server with the key it was built with (KavLive.keyFor). A build made without that
// key signs with nothing. This hooks keyFor: when the answer for Kav's server is empty, it answers the key the rider
// typed under this extension's settings instead. The key is kept only in this extension's settings on the phone; it is
// never in the source, the bundle or the build.
public class DevKey implements KavExtension {
    private static final String KAV_SERVER = "https://api.kavapp.link";
    private static final String OLD_KAV_SERVER = "https://kav.noammm.uk";

    @Override public void start(final Kav kav) {
        kav.hook("uk.noammm.kav.data.KavLive", "keyFor", new String[] {"java.lang.String", "java.lang.String"}, null, call -> {
            Object at = call.args().length > 0 ? call.args()[0] : null;
            Object now = call.result();
            if (!(now instanceof String) || !((String) now).isEmpty()) return;
            if (!KAV_SERVER.equals(at) && !OLD_KAV_SERVER.equals(at)) return;
            String typed = new JSONObject(kav.settings()).optString("server_key", "").trim();
            if (!typed.isEmpty()) call.setResult(typed);
        });
        kav.log(kav.hooked("uk.noammm.kav.data.KavLive", "keyFor", "java.lang.String", "java.lang.String")
            ? "hooked keyFor" : "keyFor isn't in this Kav");
    }
}
