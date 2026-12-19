package app.geminipatch.extension;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adds a compact draggable link button to Gemini's MainActivity so users can copy the
 * browser URL (https://gemini.google.com/app/<id>) or long-press to open it in a browser.
 */
public final class GeminiChatLink {
    private static final String TAG = "GeminiChatLink";
    private static final String PREFS = "gemini_chat_link_prefs";
    private static final String KEY_Y_FRACTION = "button_y_fraction";
    private static final String VIEW_TAG = "morphe_gemini_chat_link_btn";
    private static final int MAX_RECENT = 25;
    private static final Pattern CHAT_ID_PATTERN = Pattern.compile("^c_([0-9a-fA-F]{12,32})$");

    private static final Object LOCK = new Object();
    private static volatile String activeChatId = null;
    private static final LinkedHashMap<String, String> RECENT_CHATS = new LinkedHashMap<String, String>();

    private GeminiChatLink() {}

    /** Called reflectively from GeminiTaskHistory when loading the history drawer. */
    public static void recordHistory(String id, String title) {
        String hex = normalizeChatId(id);
        if (hex == null) return;
        String cleanTitle = (title != null && title.trim().length() > 0) ? title.trim() : ("Chat " + hex.substring(0, 8));
        synchronized (LOCK) {
            RECENT_CHATS.remove(hex);
            RECENT_CHATS.put(hex, cleanTitle);
            while (RECENT_CHATS.size() > MAX_RECENT) {
                String firstKey = RECENT_CHATS.keySet().iterator().next();
                RECENT_CHATS.remove(firstKey);
            }
        }
    }

    /** Called reflectively from ConversationUpdateCompatibility on reply/history protobufs. */
    public static void recordFromProto(Object proto) {
        if (proto == null) return;
        try {
            String found = findChatId(proto, 0);
            if (found != null) {
                String hex = normalizeChatId(found);
                if (hex != null) {
                    activeChatId = hex;
                    synchronized (LOCK) {
                        if (!RECENT_CHATS.containsKey(hex)) {
                            RECENT_CHATS.put(hex, "Active chat (" + hex.substring(0, 8) + ")");
                        }
                    }
                    Log.i(TAG, "Captured active chat id length=" + hex.length());
                }
            }
        } catch (RuntimeException ignored) {
            // Never disrupt response processing.
        }
    }

    /** Hooked at the end of MainActivity.onCreate(Bundle). */
    public static void attach(final Activity activity) {
        if (activity == null) return;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    installButton(activity);
                } catch (RuntimeException ignored) {
                    // Never crash MainActivity if view hierarchy differs.
                }
            }
        });
    }

    private static void installButton(final Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        View rootView = activity.findViewById(android.R.id.content);
        if (!(rootView instanceof FrameLayout)) return;
        final FrameLayout root = (FrameLayout) rootView;
        if (root.findViewWithTag(VIEW_TAG) != null) return;

        final int sizePx = dp(activity, 38);
        final int marginRightPx = dp(activity, 10);
        final SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int screenHeight = Math.max(dm.heightPixels, dp(activity, 640));
        float yFraction = prefs.getFloat(KEY_Y_FRACTION, 0.24f);
        int initialTop = clamp((int) (screenHeight * yFraction), dp(activity, 64), Math.max(dp(activity, 120), screenHeight - dp(activity, 140)));

        final TextView btn = new TextView(activity);
        btn.setTag(VIEW_TAG);
        btn.setText("\uD83D\uDD17");
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        btn.setGravity(Gravity.CENTER);
        btn.setContentDescription("Copy Gemini chat link");
        btn.setAlpha(0.72f);

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(Color.argb(210, 32, 33, 36));
        bg.setStroke(dp(activity, 1), Color.argb(110, 255, 255, 255));
        btn.setBackground(bg);
        btn.setElevation(dp(activity, 6));

        final FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(sizePx, sizePx);
        params.gravity = Gravity.TOP | Gravity.END;
        params.topMargin = initialTop;
        params.rightMargin = marginRightPx;
        root.addView(btn, params);

        final int touchSlop = dp(activity, 8);
        final Handler longPressHandler = new Handler(Looper.getMainLooper());
        btn.setOnTouchListener(new View.OnTouchListener() {
            float downRawY = 0f;
            int startTop = 0;
            boolean dragged = false;
            boolean longPressed = false;
            final Runnable longPressRunnable = new Runnable() {
                @Override
                public void run() {
                    if (!dragged) {
                        longPressed = true;
                        btn.setAlpha(1.0f);
                        onLongPress(activity);
                    }
                }
            };

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawY = event.getRawY();
                        startTop = params.topMargin;
                        dragged = false;
                        longPressed = false;
                        btn.setAlpha(1.0f);
                        longPressHandler.postDelayed(longPressRunnable, 550);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dy = event.getRawY() - downRawY;
                        if (Math.abs(dy) > touchSlop) {
                            dragged = true;
                            longPressHandler.removeCallbacks(longPressRunnable);
                            int maxTop = Math.max(dp(activity, 64), root.getHeight() - sizePx - dp(activity, 80));
                            params.topMargin = clamp((int) (startTop + dy), dp(activity, 48), maxTop);
                            btn.setLayoutParams(params);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        longPressHandler.removeCallbacks(longPressRunnable);
                        btn.setAlpha(0.72f);
                        if (dragged) {
                            int h = Math.max(1, root.getHeight());
                            prefs.edit().putFloat(KEY_Y_FRACTION, (float) params.topMargin / (float) h).apply();
                        } else if (!longPressed && event.getActionMasked() == MotionEvent.ACTION_UP) {
                            onTap(activity);
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private static void onTap(Activity activity) {
        String id = activeChatId;
        if (id != null) {
            copyChatUrl(activity, id);
            return;
        }
        showRecentPicker(activity, false);
    }

    private static void onLongPress(Activity activity) {
        String id = activeChatId;
        if (id != null) {
            openInBrowser(activity, id);
            return;
        }
        showRecentPicker(activity, true);
    }

    private static void showRecentPicker(final Activity activity, final boolean openBrowser) {
        final List<String> ids = new ArrayList<String>();
        final List<String> labels = new ArrayList<String>();
        synchronized (LOCK) {
            for (Map.Entry<String, String> entry : RECENT_CHATS.entrySet()) {
                ids.add(entry.getKey());
                labels.add(entry.getValue());
            }
        }
        Collections.reverse(ids);
        Collections.reverse(labels);

        if (ids.isEmpty()) {
            Toast.makeText(activity, "Open a chat or sidebar first to capture a link", Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence[] items = labels.toArray(new CharSequence[labels.size()]);
        new AlertDialog.Builder(activity)
                .setTitle(openBrowser ? "Open chat in browser" : "Copy Gemini chat link")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String id = ids.get(which);
                        activeChatId = id;
                        if (openBrowser) {
                            openInBrowser(activity, id);
                        } else {
                            copyChatUrl(activity, id);
                        }
                    }
                })
                .setNeutralButton(openBrowser ? "Copy instead" : "Open in browser", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        showRecentPicker(activity, !openBrowser);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static void copyChatUrl(Context context, String hexId) {
        String url = buildUrl(hexId);
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Gemini chat link", url));
        }
        Toast.makeText(context, "Copied link: " + url, Toast.LENGTH_SHORT).show();
    }

    private static void openInBrowser(Context context, String hexId) {
        String url = buildUrl(hexId);
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (RuntimeException ignored) {
            copyChatUrl(context, hexId);
        }
    }

    public static String buildUrl(String id) {
        String hex = normalizeChatId(id);
        return "https://gemini.google.com/app/" + (hex != null ? hex : id);
    }

    private static String normalizeChatId(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        Matcher m = CHAT_ID_PATTERN.matcher(trimmed);
        if (m.matches()) {
            return m.group(1).toLowerCase(java.util.Locale.ROOT);
        }
        return null;
    }

    private static String findChatId(Object obj, int depth) {
        if (obj == null || depth > 2) return null;
        if (obj instanceof String) {
            String s = (String) obj;
            return CHAT_ID_PATTERN.matcher(s).matches() ? s : null;
        }
        Class<?> cls = obj.getClass();
        String clsName = cls.getName();
        if (cls.isPrimitive() || cls.isArray() || clsName.startsWith("java.")
                || clsName.startsWith("android.") || clsName.startsWith("kotlin.")) {
            return null;
        }
        Field[] fields = cls.getDeclaredFields();
        int visited = 0;
        for (int i = 0; i < fields.length && visited < 24; i++) {
            Field f = fields[i];
            if (Modifier.isStatic(f.getModifiers())) continue;
            Class<?> ft = f.getType();
            if (ft.isPrimitive()) continue;
            visited++;
            try {
                f.setAccessible(true);
                Object val = f.get(obj);
                if (val instanceof String) {
                    String s = (String) val;
                    if (CHAT_ID_PATTERN.matcher(s).matches()) {
                        return s;
                    }
                } else if (depth < 2 && val != null && !(val instanceof Iterable)) {
                    String nested = findChatId(val, depth + 1);
                    if (nested != null) return nested;
                }
            } catch (IllegalAccessException | RuntimeException ignored) {
                // Skip inaccessible fields.
            }
        }
        return null;
    }

    private static int dp(Context context, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
