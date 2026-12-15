package il.kavext.kavtripshare;

import kav.kavapp.api.Kav;
import kav.kavapp.api.KavExtension;
import org.json.JSONException;
import org.json.JSONObject;

public final class KavTripShare implements KavExtension {
    @Override
    public void start(Kav kav) {
        kav.action("share", (activity, args) -> {
            if (!isExtensionTrip(args)) return false;
            kav.kavAction("share", activity, "{}");
            return true;
        });
    }

    private static boolean isExtensionTrip(String args) {
        if (args == null) return false;
        try {
            JSONObject trip = new JSONObject(args).optJSONObject("trip");
            Object provider = trip == null ? null : trip.opt("provider");
            return provider instanceof String && !((String) provider).isEmpty();
        } catch (JSONException ignored) {
            return false;
        }
    }
}
