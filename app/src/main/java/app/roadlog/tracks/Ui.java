package app.roadlog.tracks;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

final class Ui {
    static final int BACKGROUND = 0xFF18191A;
    static final int SURFACE = 0xFF242526;
    static final int INK = 0xFFF2EFE8;
    static final int SECONDARY = 0xFFB7B7B3;
    static final int ACCENT = 0xFFE9BB58;
    static final int ON_ACCENT = 0xFF20190E;
    static final int BORDER = 0xFF393A3B;
    static final int SOFT = 0xFF303132;
    static final int GOLD_TINT = 0xFF353024;
    static final int DANGER = 0xFF762E32;
    static final int DANGER_TEXT = 0xFFF3A6A4;

    // The street maps retain their light basemap; overlays and route colors are
    // deliberately independent of the dark activity/dialog palette.
    static final int MAP_SURFACE = 0xFFF5F3ED;
    static final int MAP_INK = 0xFF242523;
    static final int MAP_BORDER = 0xFFCDCDC6;
    static final int ROUTE_COLOR = 0xFFF8CA49;
    static final int ROUTE_OUTLINE = 0xFF27241D;
    static final int ROUTE_GAP = 0xFF6F7270;
    static final int ROUTE_START = 0xFF2B8A5D;
    static final int ROUTE_END = 0xFFC44242;
    static final int PREVIEW_POSITION = 0xFFDA8238;
    static final int PREVIEW_FILL = 0x34DA8238;
    static final int PREVIEW_STROKE = 0xB8DA8238;
    static final int RADIUS = 9;
    static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
    static final int WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;

    enum Icon {
        ROAD, ROUTE, CLOCK, LIST, BACKUP, WALK, BIKE, CAR, METRO, BUS, PLUS, MINUS, TARGET,
        NEXT, BACK, PLAY, STOP, IN, OUT, PHONE, SERVER, DOT, MAP, CHECK, PIN, SPEED, SETTINGS
    }

    final Context context;

    Ui(Context context) {
        this.context = context;
    }

    int dp(float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    TextView text(CharSequence value, float size, int color, boolean strong) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        view.setTypeface(Typeface.create(strong ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return view;
    }

    TextView title(CharSequence value, float size) {
        TextView view = text(value, size, INK, true);
        view.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        return view;
    }

    TextView number(CharSequence value, float size, int color) {
        TextView view = text("", size, color, true);
        view.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        view.setFontFeatureSettings("tnum");
        view.setMaxLines(1);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setAutoSizeTextTypeUniformWithConfiguration(Math.max(12, Math.round(size * 0.72f)),
                Math.round(size), 1, TypedValue.COMPLEX_UNIT_SP);
        setNumber(view, value);
        return view;
    }

    // Keep the value and its unit in the same accessible text node.
    static void setNumber(TextView view, CharSequence value) {
        if (TextUtils.equals(view.getText(), value)) return;
        int unit = value.toString().indexOf(" km");
        if (unit < 0) {
            view.setText(value);
            return;
        }
        SpannableString text = new SpannableString(value);
        text.setSpan(new RelativeSizeSpan(0.68f), unit, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        view.setText(text);
    }

    LinearLayout column() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    LinearLayout row() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    ScrollView scroll(LinearLayout content) {
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(content, new FrameLayout.LayoutParams(MATCH, WRAP));
        return scroll;
    }

    void padding(View view, int l, int t, int r, int b) {
        view.setPadding(dp(l), dp(t), dp(r), dp(b));
    }

    void gap(LinearLayout column, int height) {
        column.addView(new View(context), new LinearLayout.LayoutParams(1, dp(height)));
    }

    void space(LinearLayout row, int width) {
        row.addView(new View(context), new LinearLayout.LayoutParams(dp(width), 1));
    }

    void divider(LinearLayout layout) {
        divider(layout, BORDER);
    }

    void divider(LinearLayout layout, int color) {
        View divider = new View(context);
        divider.setBackgroundColor(color);
        boolean row = layout.getOrientation() == LinearLayout.HORIZONTAL;
        layout.addView(divider, new LinearLayout.LayoutParams(row ? dp(1) : MATCH, row ? MATCH : dp(1)));
    }

    GradientDrawable shape(int color, float radius, int border) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        if (border != 0) background.setStroke(dp(1), border);
        return background;
    }

    GradientDrawable windowBackground() {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        drawable.setColors(new int[]{0xFF322B1C, BACKGROUND});
        drawable.setGradientCenter(0.02f, 0f);
        drawable.setGradientRadius(dp(124));
        return drawable;
    }

    Drawable ripple(int fill, int radius, int outline) {
        int pressed = Color.luminance(fill) > 0.5f ? 0x20000000 : 0x1FFFFFFF;
        return new RippleDrawable(ColorStateList.valueOf(pressed), shape(fill, radius, outline),
                shape(Color.WHITE, radius, 0));
    }

    LinearLayout card(int margin) {
        LinearLayout card = column();
        card.setBackground(shape(SURFACE, RADIUS, BORDER));
        padding(card, margin, margin, margin, margin);
        return card;
    }

    View symbol(Icon icon, int color) {
        return new Glyph(context, icon, color);
    }

    FrameLayout iconButton(Icon icon, String label, int background, int color, Runnable action) {
        FrameLayout view = new FrameLayout(context);
        view.setBackground(ripple(background, RADIUS, 0));
        view.setContentDescription(label);
        view.setFocusable(true);
        view.addView(symbol(icon, color), new FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER));
        view.setOnClickListener(v -> action.run());
        return view;
    }

    LinearLayout button(String label, Icon icon, int background, int color, Runnable action) {
        return button(label, icon, background, color, 15, action);
    }

    LinearLayout button(String label, Icon icon, int background, int color, float size, Runnable action) {
        LinearLayout button = row();
        button.setGravity(Gravity.CENTER);
        padding(button, 10, 6, 10, 6);
        button.setMinimumHeight(dp(48));
        button.setBackground(ripple(background, RADIUS, background == SOFT ? BORDER : 0));
        button.setFocusable(true);
        if (icon != null) {
            button.addView(symbol(icon, color), new LinearLayout.LayoutParams(dp(19), dp(19)));
            space(button, 6);
        }
        TextView title = text(label, size, color, true);
        title.setGravity(Gravity.CENTER);
        button.addView(title, new LinearLayout.LayoutParams(WRAP, WRAP));
        if (action != null) button.setOnClickListener(v -> action.run());
        else button.setAlpha(0.62f);
        return button;
    }

    LinearLayout badge(Icon icon, int background, int color, int box, int size) {
        LinearLayout badge = row();
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(shape(background, RADIUS, 0));
        badge.setMinimumWidth(dp(box));
        badge.setMinimumHeight(dp(box));
        badge.addView(symbol(icon, color), new LinearLayout.LayoutParams(dp(size), dp(size)));
        return badge;
    }

    void styleInput(EditText input) {
        StateListDrawable border = new StateListDrawable();
        border.addState(new int[]{android.R.attr.state_focused}, shape(BACKGROUND, RADIUS, ACCENT));
        border.addState(new int[0], shape(BACKGROUND, RADIUS, BORDER));
        input.setBackground(border);
        input.setBackgroundTintList(null);
        input.setTextColor(INK);
        input.setHintTextColor(SECONDARY);
        input.setMinimumHeight(dp(46));
        padding(input, 12, 10, 12, 10);
    }

    static Icon modeIcon(String mode) {
        switch (mode) {
            case "步行": return Icon.WALK;
            case "骑行": return Icon.BIKE;
            case "开车": return Icon.CAR;
            case "地铁": return Icon.METRO;
            case "公交": return Icon.BUS;
            default: return Icon.ROUTE;
        }
    }

    private static final class Glyph extends View {
        private final Icon icon;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        Glyph(Context context, Icon icon, int color) {
            super(context);
            this.icon = icon;
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.75f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.save();
            canvas.scale(getWidth() / 24f, getHeight() / 24f);
            paint.setStyle(Paint.Style.STROKE);
            switch (icon) {
                case ROAD:
                    line(canvas, 2.5f, 21, 8.5f, 3);
                    line(canvas, 21.5f, 21, 15.5f, 3);
                    line(canvas, 12, 3, 12, 6.5f);
                    line(canvas, 12, 10, 12, 13.5f);
                    line(canvas, 12, 17.5f, 12, 21);
                    break;
                case ROUTE:
                    line(canvas, 5, 18, 10, 8, 15, 13, 20, 5);
                    dot(canvas, 5, 18, 2.4f);
                    dot(canvas, 20, 5, 2.4f);
                    break;
                case CLOCK:
                    circle(canvas, 12, 12, 8.7f);
                    line(canvas, 12, 6.7f, 12, 12, 16, 14);
                    break;
                case LIST:
                    for (int y = 5; y <= 19; y += 7) {
                        dot(canvas, 4, y, 1);
                        line(canvas, 8.5f, y, 21, y);
                    }
                    break;
                case BACKUP:
                    path.reset();
                    path.moveTo(6.5f, 18.5f);
                    path.cubicTo(0.5f, 18.5f, 0.8f, 10.3f, 6.5f, 10.1f);
                    path.cubicTo(6.7f, 3.2f, 16.3f, 2.5f, 18, 10.1f);
                    path.cubicTo(24.2f, 10.5f, 24.2f, 18.5f, 18, 18.5f);
                    path.lineTo(6.5f, 18.5f);
                    canvas.drawPath(path, paint);
                    line(canvas, 12, 21, 12, 12, 8.5f, 15.5f);
                    line(canvas, 12, 12, 15.5f, 15.5f);
                    break;
                case WALK:
                    circle(canvas, 13.2f, 4.4f, 2);
                    line(canvas, 5, 12, 9, 10, 12, 8.5f, 15.5f, 10.3f, 18.8f, 12);
                    line(canvas, 12, 8.5f, 10.5f, 15, 14.3f, 17, 16, 21);
                    line(canvas, 6.5f, 21, 10.5f, 15);
                    break;
                case BIKE:
                    circle(canvas, 5.5f, 16, 4);
                    circle(canvas, 18.5f, 16, 4);
                    line(canvas, 5.5f, 16, 9.1f, 9.7f, 15.2f, 9.7f, 12, 16, 5.5f, 16);
                    line(canvas, 18.5f, 16, 14.2f, 6, 17.6f, 6);
                    line(canvas, 7, 7.7f, 11, 7.7f);
                    break;
                case CAR:
                    box(canvas, 3, 10, 21, 17, 2);
                    line(canvas, 5, 10, 7.5f, 5.5f, 16.5f, 5.5f, 19, 10);
                    line(canvas, 6, 17, 6, 19.5f);
                    line(canvas, 18, 17, 18, 19.5f);
                    dot(canvas, 7.4f, 13.5f, 1.05f);
                    dot(canvas, 16.6f, 13.5f, 1.05f);
                    break;
                case METRO:
                case BUS:
                    box(canvas, 4.5f, 3.3f, 19.5f, 18, 3);
                    line(canvas, 5, 11.6f, 19, 11.6f);
                    line(canvas, 9.5f, 6.6f, 14.5f, 6.6f);
                    dot(canvas, 8.3f, 15, 1.05f);
                    dot(canvas, 15.7f, 15, 1.05f);
                    line(canvas, 8.5f, 18.5f, icon == Icon.BUS ? 8.5f : 6.2f, 21);
                    line(canvas, 15.5f, 18.5f, icon == Icon.BUS ? 15.5f : 17.8f, 21);
                    break;
                case PLUS:
                    line(canvas, 12, 5, 12, 19);
                    // The horizontal bar is shared with MINUS.
                case MINUS:
                    line(canvas, 5, 12, 19, 12);
                    break;
                case TARGET:
                    circle(canvas, 12, 12, 6.8f);
                    dot(canvas, 12, 12, 1.65f);
                    line(canvas, 12, 3, 12, 5.1f);
                    line(canvas, 12, 18.9f, 12, 21);
                    line(canvas, 3, 12, 5.1f, 12);
                    line(canvas, 18.9f, 12, 21, 12);
                    break;
                case NEXT:
                    line(canvas, 9, 6, 15, 12, 9, 18);
                    break;
                case BACK:
                    line(canvas, 14.5f, 5.5f, 8, 12, 14.5f, 18.5f);
                    break;
                case PLAY:
                    paint.setStyle(Paint.Style.FILL);
                    line(canvas, 8, 4.8f, 19.5f, 12, 8, 19.2f, 8, 4.8f);
                    break;
                case STOP:
                    paint.setStyle(Paint.Style.FILL);
                    box(canvas, 5.5f, 5.5f, 18.5f, 18.5f, 2.2f);
                    break;
                case IN:
                case OUT:
                    line(canvas, 5, 13.6f, 5, 19, 19, 19, 19, 13.6f);
                    line(canvas, 12, 4, 12, 14);
                    if (icon == Icon.IN) line(canvas, 8, 10, 12, 14, 16, 10);
                    else line(canvas, 8, 8, 12, 4, 16, 8);
                    break;
                case PHONE:
                    box(canvas, 6.5f, 2.8f, 17.5f, 21.2f, 2.1f);
                    line(canvas, 10.5f, 17.7f, 13.5f, 17.7f);
                    break;
                case SERVER:
                    box(canvas, 3.8f, 4, 20.2f, 10.8f, 1.5f);
                    box(canvas, 3.8f, 13.2f, 20.2f, 20, 1.5f);
                    dot(canvas, 7.5f, 7.4f, 1);
                    dot(canvas, 7.5f, 16.6f, 1);
                    line(canvas, 12, 7.4f, 16.5f, 7.4f);
                    line(canvas, 12, 16.6f, 16.5f, 16.6f);
                    break;
                case DOT:
                    dot(canvas, 12, 12, 6.3f);
                    break;
                case MAP:
                    line(canvas, 3, 6, 9, 3.5f, 15, 6, 21, 3.5f, 21, 18,
                            15, 20.5f, 9, 18, 3, 20.5f, 3, 6);
                    line(canvas, 9, 4, 9, 18);
                    line(canvas, 15, 6, 15, 20);
                    break;
                case CHECK:
                    line(canvas, 5, 12.4f, 9.1f, 16.5f, 19, 6.5f);
                    break;
                case PIN:
                    path.reset();
                    path.moveTo(12, 22);
                    path.cubicTo(9.5f, 18.5f, 5, 13.5f, 5, 9);
                    path.cubicTo(5, 0.2f, 19, 0.2f, 19, 9);
                    path.cubicTo(19, 13.5f, 14.5f, 18.5f, 12, 22);
                    canvas.drawPath(path, paint);
                    circle(canvas, 12, 9, 2.3f);
                    break;
                case SPEED:
                    canvas.drawArc(3, 3, 21, 21, 145, 250, false, paint);
                    line(canvas, 12, 12, 16.8f, 7.5f);
                    dot(canvas, 12, 12, 1.5f);
                    line(canvas, 6.1f, 12, 4, 12);
                    line(canvas, 12, 4, 12, 6);
                    line(canvas, 18, 12, 20, 12);
                    break;
                case SETTINGS:
                    circle(canvas, 12, 12, 7);
                    circle(canvas, 12, 12, 2.7f);
                    for (int angle = 0; angle < 360; angle += 45) {
                        canvas.save();
                        canvas.rotate(angle, 12, 12);
                        line(canvas, 10.5f, 5, 10.5f, 2.5f, 13.5f, 2.5f, 13.5f, 5);
                        canvas.restore();
                    }
                    break;
            }
            canvas.restore();
        }

        private void line(Canvas canvas, float... positions) {
            path.reset();
            path.moveTo(positions[0], positions[1]);
            for (int i = 2; i < positions.length; i += 2) path.lineTo(positions[i], positions[i + 1]);
            canvas.drawPath(path, paint);
        }

        private void box(Canvas canvas, float l, float t, float r, float b, float radius) {
            canvas.drawRoundRect(l, t, r, b, radius, radius, paint);
        }

        private void circle(Canvas canvas, float x, float y, float radius) {
            canvas.drawCircle(x, y, radius, paint);
        }

        private void dot(Canvas canvas, float x, float y, float radius) {
            paint.setStyle(Paint.Style.FILL);
            circle(canvas, x, y, radius);
            paint.setStyle(Paint.Style.STROKE);
        }
    }
}
