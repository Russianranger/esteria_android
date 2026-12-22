package io.github.russianranger.esteria;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Small-screen realm selection and maintenance pages. The landscape stays fixed while a page scrolls. */
final class RealmLauncher extends FrameLayout {
    static final int GOLD = 0xffe1bc76, INK = 0xff211c15, PAPER = 0xfff5edda, MUTED = 0xffb8c7d3;
    static final int PLAY = 0, SETUP = 1, OPTIONS = 2, TOOLS = 3;
    final LinearLayout play, setup, options, tools, footer;
    private final LinearLayout[] pages = new LinearLayout[4];
    private final Button[] tabs = new Button[4];
    private final ScrollView scroll;
    private final Activity activity;
    private final Typeface display;
    // The active profile's realm: its name, then the server and client it runs.
    private final TextView realm, realmDetails;
    /** The status strip: what runs now (a build, a preparation), on every page; tap opens it. */
    private final TextView strip;
    private Runnable stripTap;
    private int selected;

    RealmLauncher(Activity activity, int initialPage) {
        super(activity);
        this.activity = activity;
        display = getResources().getFont(R.font.cinzel);
        ImageView art = new ImageView(activity);
        art.setImageResource(R.drawable.mulgore);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(art, new LayoutParams(-1, -1));
        scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xfa15201e, 0xf71c2421, 0xed22271f}));
        addView(scroll, new LayoutParams(-1, -1, Gravity.START));
        LinearLayout column = column();
        column.setPadding(dp(22), dp(18), dp(22), dp(12));
        scroll.addView(column);
        TextView title = label(BuildConfig.APP_NAME, 40, GOLD);
        title.setIncludeFontPadding(false);
        title.setTypeface(display, Typeface.BOLD);
        // One line: a name wider than the panel (see onMeasure) is set as large as fits.
        float width = title.getPaint().measureText(BuildConfig.APP_NAME), room = dp(360) - 2 * dp(22);
        if (width > room) title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, title.getTextSize() * room / width * 0.98f);
        title.setSingleLine(true);
        column.addView(title);
        // Filled in by the launcher once the session service reports the active profile.
        realm = label("Local realm", 14, PAPER);
        column.addView(realm);
        realmDetails = label("", 12, MUTED);
        realmDetails.setVisibility(View.GONE);
        column.addView(realmDetails);
        strip = label("", 14, GOLD);
        strip.setFocusable(true);
        strip.setClickable(true);
        strip.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable stripPlate = new GradientDrawable();
        stripPlate.setColor(0xee2c2a1f);
        stripPlate.setStroke(Math.max(1, dp(1)), 0xffb8975a);
        stripPlate.setCornerRadius(dp(6));
        strip.setBackground(stripPlate);
        strip.setVisibility(View.GONE);
        strip.setOnClickListener(view -> { Runnable tap = stripTap; if (tap != null) tap.run(); });
        LinearLayout.LayoutParams stripSize = new LinearLayout.LayoutParams(-1, -2);
        stripSize.setMargins(0, dp(10), 0, 0);
        column.addView(strip, stripSize);
        LinearLayout navigation = new LinearLayout(activity);
        LinearLayout.LayoutParams navSize = new LinearLayout.LayoutParams(-1,-2);
        navSize.setMargins(0,dp(14),0,dp(8));
        column.addView(navigation,navSize);
        String[] names = {"Play","Setup","Options","Tools"};
        for (int i=0;i<names.length;i++) {
            final int page=i;
            Button tab = new Button(activity);
            tab.setText(names[i]); tab.setAllCaps(false);
            tab.setTypeface(display, Typeface.BOLD);
            tab.setTextSize(14); tab.setSingleLine(true);
            tab.setPadding(0,0,0,0); tab.setMinWidth(0); tab.setMinimumWidth(0);
            tab.setOnClickListener(v -> select(page));
            tabs[i]=tab;
            navigation.addView(tab,new LinearLayout.LayoutParams(0,dp(48),1));
        }
        for (int i=0;i<pages.length;i++) {pages[i]=column(); column.addView(pages[i]);}
        play=pages[PLAY]; setup=pages[SETUP]; options=pages[OPTIONS]; tools=pages[TOOLS];
        footer=column(); column.addView(footer);
        select(initialPage);
    }
    int selectedPage() {return selected;}
    int pageCount() {return pages.length;}
    /** Shows the page and highlights its first control (its tab when it has none enabled). */
    void selectAndHighlight(int page) {
        select(page);
        ControllerNavigation.highlightFirst(pages[selected], tabs[selected]);
    }
    /** Shows the status strip with {@code text} (tap runs {@code tap}), or hides it for null. */
    void showStrip(String text, Runnable tap) {
        stripTap = tap;
        boolean shown = text != null && !text.isEmpty();
        if (shown && !android.text.TextUtils.equals(strip.getText(), text)) strip.setText(text);
        strip.setVisibility(shown ? View.VISIBLE : View.GONE);
    }
    /** The realm under the title: the active profile, then the server and client it runs. */
    void showRealm(String name,String details) {
        if (!android.text.TextUtils.equals(realm.getText(),name)) realm.setText(name);
        boolean shown = details != null && !details.isEmpty();
        if (shown && !android.text.TextUtils.equals(realmDetails.getText(),details)) realmDetails.setText(details);
        realmDetails.setVisibility(shown ? View.VISIBLE : View.GONE);
    }
    void select(int page) {
        selected = Math.max(0,Math.min(pages.length-1,page));
        for (int i=0;i<pages.length;i++) {
            boolean active = i==selected;
            pages[i].setVisibility(active ? View.VISIBLE : View.GONE);
            tabs[i].setSelected(active);
            tabs[i].setTextColor(active ? INK : PAPER);
            tabs[i].setBackground(background(active,getResources().getDisplayMetrics().density));
        }
        scroll.scrollTo(0,0);
    }
    @Override protected void onMeasure(int w,int h) {
        // The art gets a full horizon on a handheld, while portrait retains usable controls.
        scroll.getLayoutParams().width=Math.min(MeasureSpec.getSize(w),dp(360));
        super.onMeasure(w,h);
    }
    void style(Button button,boolean primary) { styleButton(button,primary,display); }
    /** The launcher's display face (Cinzel), for step titles. */
    Typeface display() { return display; }
    /** The launcher's button look, for other screens (the build screen, the guide) too. */
    static void styleButton(Button button,boolean primary,Typeface display) {
        float density=button.getResources().getDisplayMetrics().density;
        button.setAllCaps(false);
        button.setTextSize(primary?19:15);
        if(primary&&display!=null)button.setTypeface(display,Typeface.BOLD);
        button.setGravity(Gravity.CENTER);
        button.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[]{}},
                new int[]{0xffaaa79c,primary?INK:PAPER}));
        button.setBackground(background(primary,density));
        int pad=Math.round(10*density),vertical=Math.round(6*density);
        button.setPadding(pad,vertical,pad,vertical);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
        lp.setMargins(0,Math.round(3*density),0,Math.round(3*density));
        button.setLayoutParams(lp); button.setMinHeight(Math.round((primary?54:48)*density));
    }
    private static StateListDrawable background(boolean primary,float density) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled},plate(0xff343935,0xff54584d,density));
        states.addState(new int[]{android.R.attr.state_pressed},plate(0xff997947,0xffffde94,density));
        states.addState(new int[]{android.R.attr.state_focused},plate(primary?0xffe6c995:0xff485449,0xffffe8a0,density));
        states.addState(new int[]{},plate(primary?0xffd7b677:0xff293630,primary?0xfff4d996:0xff736649,density));
        return states;
    }
    private static GradientDrawable plate(int color,int rim,float density) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color); shape.setStroke(Math.max(1,Math.round(density)),rim); shape.setCornerRadius(4*density);
        return shape;
    }
    private LinearLayout column(){LinearLayout c=new LinearLayout(activity);c.setOrientation(LinearLayout.VERTICAL);return c;}
    private TextView label(String value,int size,int color){
        TextView label=new TextView(activity);label.setText(value);label.setTextSize(size);label.setTextColor(color);return label;
    }
    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
}
