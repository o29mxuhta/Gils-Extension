package il.kavext.israelrail;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kav.kavapp.api.KavUi;

/** One station's existing next departures. No claim about a full day or any other day. */
final class NextTrainGrid extends LinearLayout {
    static final class Train {
        final String hour, title, detail;
        Train(String hour, String title, String detail) { this.hour=hour; this.title=title; this.detail=detail; }
    }
    final Context ctx;
    final KavUi ui;
    final Map<String,List<Train>> trains = new LinkedHashMap<>();
    String active;
    int columns = 3;

    NextTrainGrid(Context ctx, KavUi ui, List<Train> data) {
        super(ctx); this.ctx = ctx; this.ui = ui;
        setOrientation(VERTICAL);
        setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        for (Train t : data) trains.computeIfAbsent(t.hour, h -> new ArrayList<>()).add(t);
        active = trains.keySet().iterator().next();
        drawGrid();
    }

    int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        int fit = w >= dp(332) ? 4 : w >= dp(224) ? 3 : w >= dp(152) ? 2 : 1;
        if (fit != columns) { columns = fit; post(this::drawGrid); }
    }

    void drawGrid() {
        removeAllViews();
        addView(ui.header(ctx,"יציאות קרובות"));
        addView(ui.row(ctx,"info","לחצו על שעת יציאה לפרטי הרכבת",null,null));
        LinearLayout row=null, detail=null;
        int index=0;
        for (Map.Entry<String,List<Train>> e : trains.entrySet()) {
            if (index%columns==0) {
                if (detail!=null) {addView(detail);detail=null;}
                row = new LinearLayout(ctx); row.setWeightSum(columns);
                addView(row, new LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT));
            }
            String hour = e.getKey(); boolean chosen=hour.equals(active);
            View button=ui.button(ctx,hour,chosen,()->{
                if (!hour.equals(active)) {active=hour;drawGrid();}
            });
            button.setMinimumHeight(dp(48)); button.setSelected(chosen);
            button.setContentDescription(hour + ", " + e.getValue().size() + " יציאות" + (chosen ? ", נבחר" : ""));
            LayoutParams p=new LayoutParams(0,LayoutParams.WRAP_CONTENT,1);p.setMarginEnd(dp(4));p.bottomMargin=dp(4);row.addView(button,p);
            if (chosen) {
                detail = new LinearLayout(ctx); detail.setOrientation(VERTICAL);
                for (Train t : e.getValue()) detail.addView(ui.row(ctx,"train",t.title,t.detail.isEmpty()?null:t.detail,null));
            }
            index++;
        }
        if (detail!=null) addView(detail);
    }
}
