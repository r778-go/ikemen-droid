package org.libsdl.app;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.ikemen_engine.ikemen_go.R;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class ControllerOverlay extends RelativeLayout {
    private int virtualDeviceId;
    private int hatX, hatY = 0;
    private final Map<Integer, Set<Integer>> pointerStates = new HashMap<>(); // PointerID -> Keycode/Axis
    private boolean isInitialized = false;

    // ------------------------------------------------------------------
    // Layout customization (edit mode)
    // ------------------------------------------------------------------
    private static final String LAYOUT_PREFS = "ControllerLayout";
    private static final String LAYOUT_KEY = "layout_v1";
    private static final int DEFAULT_COLOR = 0x888888;

    private static final String[] BTN_KEYS = {"a", "b", "x", "y", "d", "z", "w", "c", "start", "back"};
    private static final String[] BTN_LABELS = {"A", "B", "X", "Y", "D", "Z", "W", "C", "Start", "Menu"};
    private static final int[] BTN_CODES = {96, 97, 99, 100, 102, 103, 4004, 4005, 108, 109};
    private static final int[] SWATCHES = {0x888888, 0xD32F2F, 0x1976D2, 0x388E3C, 0xFBC02D, 0xEEEEEE, 0x222222};

    private static class Item {
        String key;
        String label;
        int code = -1;          // -1 = not a button (d-pad / sticks)
        View view;
        boolean extra;          // user-added button
        boolean styleable;      // supports shape + color
        boolean hidden;
        float dx, dy;           // dp. Built-ins: offset from default spot. Extras: position from top-left.
        float scale = 1f;
        float alpha = 1f;
        int shape = 0;          // 0 circle, 1 rounded square, 2 square
        int color = DEFAULT_COLOR;

        void reset() {
            dx = 0;
            dy = 0;
            scale = 1f;
            alpha = 1f;
            shape = 0;
            color = DEFAULT_COLOR;
            hidden = false;
        }
    }

    private final List<Item> items = new ArrayList<>();
    private int nextExtraId = 1;
    private boolean editMode = false;
    private Item selected;
    private boolean dragging = false;
    private float lastTouchX, lastTouchY;
    private String editSnapshot;
    private boolean panelGesture = false;
    private Paint highlightPaint;

    private TextView gearView;
    private LinearLayout editPanel;
    private TextView titleTv;
    private SeekBar sizeSb, alphaSb;
    private Button hideBtn;
    private LinearLayout styleRow;

    public int getPhysicalJoystickCount() {
        int count = 0;
        int[] deviceIds = InputDevice.getDeviceIds();
        for (int id : deviceIds) {
            InputDevice dev = InputDevice.getDevice(id);
            // Check if the device is a physical joystick or gamepad
            // OLD LOGIC: Checked only flags (Let sensors through)
            // NEW LOGIC: Checks isRealGamepad (Stricter filtering by querying for buttons)
            if (isRealGamepad(dev)) {
                count++;
            }
        }
        return count;
    }

    // Helper to distinguish real controllers from "Ghost" sensors
    private boolean isRealGamepad(InputDevice device) {
        if (device == null) return false;

        int sources = device.getSources();
        boolean isJoystick = ((sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) ||
                ((sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD);

        // Must identify as joystick/gamepad
        if (!isJoystick) return false;

        // Ignore virtual devices (optional, prevents software loopbacks)
        if (device.isVirtual()) return false;

        // Ghost filter, does it have actual buttons?
        // Sensors report as Joysticks but have NO buttons.
        // Real gamepads always have at least one of these.
        int[] keysToCheck = {
                android.view.KeyEvent.KEYCODE_BUTTON_A,
                android.view.KeyEvent.KEYCODE_BUTTON_B,
                android.view.KeyEvent.KEYCODE_BUTTON_X,
                android.view.KeyEvent.KEYCODE_BUTTON_Y,
                android.view.KeyEvent.KEYCODE_BUTTON_START,
                android.view.KeyEvent.KEYCODE_BUTTON_SELECT,
        };

        boolean[] hasKeys = device.hasKeys(keysToCheck);
        for (boolean exists : hasKeys) {
            if (exists) return true; // It has any of these buttons, it's a real gamepad
        }

        return false; // No buttons, its a sensor, ignore it
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (!isInitialized) {
            initializeVirtualController();
            isInitialized = true;
        }
        // In edit mode, let the edit panel receive its own touches.
        if (editMode && editPanel != null) {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                RectF r = boundsOf(editPanel);
                panelGesture = r.contains(ev.getX(), ev.getY());
            }
            if (panelGesture) return false;
        }
        return true;
    }

    private int leftJoyPointerId = -1;
    private int rightJoyPointerId = -1;

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (editMode) {
            return handleEditTouch(event);
        }

        int action = event.getActionMasked();
        int index = event.getActionIndex();
        int pId = event.getPointerId(index);

        // Get raw coordinates for global hit detection
        float x = event.getX(index);
        float y = event.getY(index);

        // Tap on the small "Edit" label opens the layout editor
        if (action == MotionEvent.ACTION_DOWN && isGearHit(x, y)) {
            enterEditMode();
            return true;
        }

        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            // Check Joysticks first
            if (isViewAtLocation(findViewById(R.id.left_analog), x, y)) {
                leftJoyPointerId = pId;
            } else if (isViewAtLocation(findViewById(R.id.right_analog), x, y)) {
                rightJoyPointerId = pId;
            } else {
                // If not a stick, it's a button/dpad
                updatePointer(pId, getButtonsAt(x, y));
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            for (int i = 0; i < event.getPointerCount(); i++) {
                int movePId = event.getPointerId(i); // The stable ID

                // Get coordinates specifically for THIS pointer index
                float mx = event.getX(i);
                float my = event.getY(i);

                if (movePId == leftJoyPointerId) {
                    updateJoystickLogic(findViewById(R.id.left_analog), mx, my);
                } else if (movePId == rightJoyPointerId) {
                    updateJoystickLogic(findViewById(R.id.right_analog), mx, my);
                } else {
                    Set<Integer> currentButtons = getButtonsAt(mx, my);
                    Set<Integer> lastButtons = pointerStates.get(movePId);

                    // If the sets are different, update the physical state
                    if (!currentButtons.equals(lastButtons)) {
                        updatePointer(movePId, currentButtons);
                    }
                }
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_CANCEL) {
            if (pId == leftJoyPointerId) {
                resetJoystick(findViewById(R.id.left_analog));
                leftJoyPointerId = -1;
            } else if (pId == rightJoyPointerId) {
                resetJoystick(findViewById(R.id.right_analog));
                rightJoyPointerId = -1;
            } else {
                releasePointer(pId);
            }
        }

        updateDpadState(event);
        return true;
    }

    private void updateJoystickLogic(View v, float x, float y) {
        if (!(v instanceof JoystickOverlay)) return;
        JoystickOverlay joy = (JoystickOverlay) v;

        // Bounds already include the user's move/scale
        RectF b = boundsOf(v);
        float s = v.getScaleX() <= 0f ? 1f : v.getScaleX();
        float centerX = b.centerX();
        float centerY = b.centerY();
        float radius = b.width() / 3f;
        if (radius <= 0f) return;

        float dx = x - centerX;
        float dy = y - centerY;
        float distance = (float) Math.sqrt(dx * dx + dy * dy);

        if (distance > radius) {
            dx = (dx / distance) * radius;
            dy = (dy / distance) * radius;
        }

        joy.updateVisualPos((v.getWidth() / 2f) + dx / s, (v.getHeight() / 2f) + dy / s);
        joy.sendToSDL(dx / radius, dy / radius);
    }

    private void resetJoystick(View v) {
        if (!(v instanceof JoystickOverlay)) return;
        JoystickOverlay joy = (JoystickOverlay) v;
        joy.updateVisualPos(v.getWidth() / 2f, v.getHeight() / 2f);
        joy.sendToSDL(0, 0);
    }

    private void updatePointer(int pointerId, Set<Integer> newCodes) {
        Set<Integer> oldCodes = pointerStates.get(pointerId);
        if (oldCodes == null) oldCodes = new HashSet<>();
        // Find buttons that were RELEASED (in old set, not in new)
        for (Integer oldCode : oldCodes) {
            if (!newCodes.contains(oldCode)) {
                handleInput(oldCode, false);
            }
        }
        // Find buttons that were PRESSED (in new set, not in old)
        for (Integer newCode : newCodes) {
            if (!oldCodes.contains(newCode)) {
                handleInput(newCode, true);
            }
        }
        // Save the new state for this finger
        pointerStates.put(pointerId, newCodes);
    }

    private void releasePointer(int pointerId) {
        Set<Integer> lastCodes = pointerStates.remove(pointerId);
        if (lastCodes != null) {
            for (Integer code : lastCodes) {
                handleInput(code, false);
            }
        }
    }

    private void handleInput(final int code, boolean pressed) {
        if (code == -1) return;

        if (code >= 4000) { // TRIGGERS
            int axis = code - 4000;
            SDLControllerManager.onNativeJoy(virtualDeviceId, axis, pressed ? 1.0f : 0.0f);
        }
        else if (code >= 1000) {
            // D-PAD visuals only (Logic remains in updateDpadState)
        }
        else { // STANDARD BUTTONS
            if (pressed) {
                SDLControllerManager.onNativeHat(virtualDeviceId, 0, hatX, hatY);
                int result = SDLControllerManager.onNativePadDown(virtualDeviceId, code);
                if (result < 0) {
                    android.util.Log.e("SDL", "INPUT FAILURE: Device " + virtualDeviceId + " rejected button " + code);
                }
            } else {
                SDLControllerManager.onNativePadUp(virtualDeviceId, code);
            }
        }

        // Always update visuals
        updateButtonVisual(code, pressed);
    }

    private void updateButtonVisual(int code, boolean pressed) {
        for (Item it : items) {
            if (it.code == code && it.view != null) {
                it.view.setPressed(pressed);
            }
        }
    }

    private void updateDpadState(MotionEvent event) {
        int newX = 0, newY = 0;
        int action = event.getActionMasked();

        if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) {
            View container = findViewById(R.id.dpad_container);
            if (container == null || container.getVisibility() != View.VISIBLE) return;

            // Bounds already include the user's move/scale
            RectF cb = boundsOf(container);
            float centerX = cb.centerX();
            float centerY = cb.centerY();
            float radius = cb.width() / 2f;

            for (int i = 0; i < event.getPointerCount(); i++) {
                if (action == MotionEvent.ACTION_POINTER_UP && i == event.getActionIndex()) continue;

                float x = event.getX(i);
                float y = event.getY(i);

                // Calculate distance from center (Pythagoras)
                float dx = x - centerX;
                float dy = y - centerY;
                float distance = (float) Math.sqrt(dx * dx + dy * dy);

                // Only process if the finger is actually touching the D-Pad area
                // (with  a small "deadzone" in the middle so neutral is easy to hit)
                if (distance > (radius * 0.2f) && distance < (radius * 1.5f)) {
                    // Calculate angle in degrees (0 to 360)
                    double angle = Math.toDegrees(Math.atan2(dy, dx));
                    if (angle < 0) angle += 360;

                    // Map angle to 8 directions with wider diagonals
                    // Cardinals get 30 degrees, Diagonals get 60 degrees
                    if (angle >= 345 || angle < 15)        newX = 1;  // Right (Narrower)
                    else if (angle >= 15  && angle < 75)   { newX = 1; newY = 1; }   // Down-Right (Wider)
                    else if (angle >= 75  && angle < 105)  newY = 1; // Down
                    else if (angle >= 105 && angle < 165)  { newX = -1; newY = 1; }  // Down-Left
                    else if (angle >= 165 && angle < 195)  newX = -1; // Left
                    else if (angle >= 195 && angle < 255)  { newX = -1; newY = -1; } // Up-Left
                    else if (angle >= 255 && angle < 285)  newY = -1; // Up
                    else if (angle >= 285 && angle < 345)  { newX = 1; newY = -1; }  // Up-Right

                    break; // One finger is enough for the D-pad
                }
            }
        }

        if (newX != hatX || newY != hatY) {
            hatX = newX;
            hatY = newY;
            SDLControllerManager.onNativeHat(virtualDeviceId, 0, hatX, hatY);
            updateDpadVisual(hatX, hatY);
        }
    }

    private int dpToPx(int dp) {
        float density = getContext().getResources().getDisplayMetrics().density;
        return Math.round((float) dp * density);
    }

    private float density() {
        return getContext().getResources().getDisplayMetrics().density;
    }

    // Bounds of a view in this overlay's coordinates, including the user's translation and scale.
    private RectF boundsOf(View v) {
        int[] a = new int[2];
        int[] b = new int[2];
        v.getLocationOnScreen(a);
        this.getLocationOnScreen(b);
        float w = v.getWidth() * v.getScaleX();
        float h = v.getHeight() * v.getScaleY();
        float l = a[0] - b[0];
        float t = a[1] - b[1];
        return new RectF(l, t, l + w, t + h);
    }

    private Set<Integer> getButtonsAt(float x, float y) {
        Set<Integer> detectedButtons = new HashSet<>();

        // Define a "padding" factor in pixels. This allows the thumb to trigger
        // two buttons if it's in the gap between them.
        int padding = dpToPx(16);

        for (Item it : items) {
            if (it.code < 0 || it.view == null || it.hidden) continue;
            RectF r = boundsOf(it.view);
            if (x >= r.left - padding && x <= r.right + padding
                    && y >= r.top - padding && y <= r.bottom + padding) {
                detectedButtons.add(it.code);
            }
        }

        return detectedButtons;
    }

    private void updateDpadVisual(int hX, int hY) {
        findViewById(R.id.dp_up).setPressed(hY == -1);
        findViewById(R.id.dp_down).setPressed(hY == 1);
        findViewById(R.id.dp_left).setPressed(hX == -1);
        findViewById(R.id.dp_right).setPressed(hX == 1);
    }

    // Helper to check if a finger is inside a specific view's area
    private boolean isViewAtLocation(View v, float x, float y) {
        if (v == null || v.getVisibility() != View.VISIBLE) return false;
        RectF r = boundsOf(v);
        return x >= r.left && x <= r.right && y >= r.top && y <= r.bottom;
    }

    public ControllerOverlay(Context context) {
        super(context);
        this.setClickable(true);
        this.setFocusable(true);
        this.setEnabled(true);
        this.setMotionEventSplittingEnabled(true);

        // Inflate the buttons
        LayoutInflater inflater = LayoutInflater.from(context);
        View vc = inflater.inflate(R.layout.virtual_controller, this, true);
        disableAllTouches(vc);

        buildItems();
        createGearView();
        loadLayout();
    }

    private void disableAllTouches(View v) {
        v.setClickable(false);
        v.setFocusable(false);
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                disableAllTouches(vg.getChildAt(i));
            }
        }
    }

    public void initializeVirtualController() {
        android.util.Log.i("ControllerOverlay", "DEBUG: initializing virtual joystick...");
        virtualDeviceId = getPhysicalJoystickCount();
        pointerStates.clear();
        hatX = 0;
        hatY = 0;
        android.util.Log.i("ControllerOverlay", String.format("DEBUG: virtualDeviceID = %d", virtualDeviceId));
        SDLControllerManager.nativeRemoveJoystick(virtualDeviceId);
        ensureJoystickAlive();
        // Initialize the joysticks
        JoystickOverlay ls = findViewById(R.id.left_analog);
        ls.setAttrs(virtualDeviceId, 0, 1);

        JoystickOverlay rs = findViewById(R.id.right_analog);
        rs.setAttrs(virtualDeviceId, 2, 3);

        for (int i = 0; i < 6; i++) {
            SDLControllerManager.onNativeJoy(virtualDeviceId, i, 0.00390625f);
            SDLControllerManager.onNativeJoy(virtualDeviceId, i, 0.0f);
        }
        SDLControllerManager.onNativeHat(virtualDeviceId, 0, 0, 0);
        android.util.Log.i("ControllerOverlay", "DEBUG: virtual joystick initialized!");
        isInitialized = true;
    }

    private int ensureJoystickAlive() {
        return SDLControllerManager.nativeAddJoystick(virtualDeviceId, "Xbox 360 Controller", "Gamepad", 0x045E, 0x028E, false, 0xFFF, 6, 0x3F, 1, 0);
    }

    // ==================================================================
    // Items (every control the user can move / resize / restyle / hide)
    // ==================================================================
    private void buildItems() {
        items.clear();
        int[] ids = {R.id.btn_a, R.id.btn_b, R.id.btn_x, R.id.btn_y, R.id.btn_d,
                R.id.btn_z, R.id.btn_w, R.id.btn_c, R.id.btn_start, R.id.btn_back};
        for (int i = 0; i < BTN_KEYS.length; i++) {
            Item it = new Item();
            it.key = BTN_KEYS[i];
            it.label = BTN_LABELS[i];
            it.code = BTN_CODES[i];
            it.view = findViewById(ids[i]);
            it.styleable = true;
            items.add(it);
        }
        items.add(makePlainItem("dpad", "D-Pad", R.id.dpad_container));
        items.add(makePlainItem("left_analog", "Left stick", R.id.left_analog));
        items.add(makePlainItem("right_analog", "Right stick", R.id.right_analog));
        disableClipping();
    }

    // Lets controls be dragged outside the box of the layout they were declared in
    // (otherwise Android clips them, which made Menu and Start vanish when moved).
    private void disableClipping() {
        setClipChildren(false);
        setClipToPadding(false);
        for (Item it : items) {
            if (it.view == null) continue;
            ViewParent p = it.view.getParent();
            while (p instanceof ViewGroup && p != this) {
                ViewGroup g = (ViewGroup) p;
                g.setClipChildren(false);
                g.setClipToPadding(false);
                p = g.getParent();
            }
        }
    }

    // The old "Select Game Folder" button is not shown any more (it is in the edit panel instead).
    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        hideFolderButton();
    }

    private void hideFolderButton() {
        ViewParent p = getParent();
        if (!(p instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) p;
        String label = getContext().getString(R.string.game_folder_str);
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c instanceof Button && label.contentEquals(((Button) c).getText())) {
                c.setVisibility(View.GONE);
            }
        }
    }

    private Item makePlainItem(String key, String label, int viewId) {
        Item it = new Item();
        it.key = key;
        it.label = label;
        it.view = findViewById(viewId);
        it.styleable = false;
        return it;
    }

    private Item findItem(String key) {
        for (Item it : items) {
            if (it.key.equals(key)) return it;
        }
        return null;
    }

    private int codeIndex(int code) {
        for (int i = 0; i < BTN_CODES.length; i++) {
            if (BTN_CODES[i] == code) return i;
        }
        return -1;
    }

    // A user-added button that acts like one of the standard ones.
    private Item createExtra(int code) {
        int idx = codeIndex(code);
        Item it = new Item();
        it.key = "extra" + (nextExtraId++);
        it.extra = true;
        it.styleable = true;
        it.code = code;
        it.label = idx >= 0 ? BTN_LABELS[idx] : "?";

        Button b = new Button(getContext());
        b.setText(it.label);
        b.setAllCaps(false);
        b.setClickable(false);
        b.setFocusable(false);
        b.setPadding(0, 0, 0, 0);
        RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(dpToPx(55), dpToPx(55));
        int pos = Math.min(1, getChildCount());
        addView(b, pos, lp);
        it.view = b;
        items.add(it);
        return it;
    }

    private void removeExtra(Item it) {
        if (it.view != null) removeView(it.view);
        items.remove(it);
    }

    // ------------------------------------------------------------------
    // Appearance
    // ------------------------------------------------------------------
    private int luminance(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        return (int) (0.299f * r + 0.587f * g + 0.114f * b);
    }

    private int darken(int rgb) {
        int r = ((rgb >> 16) & 0xFF) / 2;
        int g = ((rgb >> 8) & 0xFF) / 2;
        int b = (rgb & 0xFF) / 2;
        return (r << 16) | (g << 8) | b;
    }

    private GradientDrawable makeShape(Item it, int rgb) {
        GradientDrawable d = new GradientDrawable();
        if (it.shape == 0) {
            d.setShape(GradientDrawable.OVAL);
        } else {
            d.setShape(GradientDrawable.RECTANGLE);
            d.setCornerRadius(it.shape == 1 ? dpToPx(14) : 0f);
        }
        d.setColor(0x88000000 | (rgb & 0xFFFFFF));
        d.setStroke(dpToPx(2), 0x88FFFFFF);
        return d;
    }

    private void applyBackground(Item it) {
        if (!it.styleable || it.view == null) return;
        StateListDrawable sl = new StateListDrawable();
        sl.addState(new int[]{android.R.attr.state_pressed}, makeShape(it, darken(it.color)));
        sl.addState(new int[]{}, makeShape(it, it.color));
        it.view.setBackground(sl);
        if (it.view instanceof TextView) {
            ((TextView) it.view).setTextColor(luminance(it.color) < 110 ? Color.WHITE : Color.BLACK);
        }
    }

    // Position, size, opacity and visibility
    private void applyGeometry(Item it) {
        View v = it.view;
        if (v == null) return;
        float d = density();
        v.setTranslationX(it.dx * d);
        v.setTranslationY(it.dy * d);
        v.setScaleX(it.scale);
        v.setScaleY(it.scale);
        if (it.hidden) {
            if (editMode) {
                v.setVisibility(View.VISIBLE);
                v.setAlpha(0.25f); // ghost so it can still be selected and restored
            } else {
                v.setVisibility(View.INVISIBLE);
            }
        } else {
            v.setVisibility(View.VISIBLE);
            v.setAlpha(it.alpha);
        }
    }

    private void applyAll() {
        for (Item it : items) {
            applyGeometry(it);
            applyBackground(it);
        }
    }

    // ------------------------------------------------------------------
    // Saving / loading
    // ------------------------------------------------------------------
    private String toJson() {
        try {
            JSONArray arr = new JSONArray();
            for (Item it : items) {
                JSONObject o = new JSONObject();
                o.put("key", it.key);
                o.put("extra", it.extra);
                o.put("code", it.code);
                o.put("dx", (double) it.dx);
                o.put("dy", (double) it.dy);
                o.put("scale", (double) it.scale);
                o.put("alpha", (double) it.alpha);
                o.put("shape", it.shape);
                o.put("color", it.color);
                o.put("hidden", it.hidden);
                arr.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("items", arr);
            return root.toString();
        } catch (Exception e) {
            android.util.Log.e("ControllerOverlay", "toJson failed", e);
            return null;
        }
    }

    private void resetToDefaults() {
        Iterator<Item> iter = items.iterator();
        while (iter.hasNext()) {
            Item it = iter.next();
            if (it.extra) {
                if (it.view != null) removeView(it.view);
                iter.remove();
            } else {
                it.reset();
            }
        }
    }

    private void applyJson(String s) {
        resetToDefaults();
        if (s == null) return;
        try {
            JSONArray arr = new JSONObject(s).getJSONArray("items");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Item it;
                if (o.optBoolean("extra", false)) {
                    it = createExtra(o.optInt("code", 96));
                } else {
                    it = findItem(o.optString("key", ""));
                }
                if (it == null) continue;
                it.dx = (float) o.optDouble("dx", 0);
                it.dy = (float) o.optDouble("dy", 0);
                it.scale = (float) o.optDouble("scale", 1);
                it.alpha = (float) o.optDouble("alpha", 1);
                it.shape = o.optInt("shape", 0);
                it.color = o.optInt("color", DEFAULT_COLOR);
                it.hidden = o.optBoolean("hidden", false);
                if (it.scale < 0.3f) it.scale = 0.3f;
                if (it.scale > 3f) it.scale = 3f;
                if (it.alpha < 0.05f) it.alpha = 0.05f;
                if (it.alpha > 1f) it.alpha = 1f;
            }
        } catch (Exception e) {
            android.util.Log.e("ControllerOverlay", "applyJson failed, using defaults", e);
            resetToDefaults();
        }
    }

    private void loadLayout() {
        SharedPreferences prefs = getContext().getSharedPreferences(LAYOUT_PREFS, Context.MODE_PRIVATE);
        applyJson(prefs.getString(LAYOUT_KEY, null));
        applyAll();
    }

    private void saveLayout() {
        String s = toJson();
        if (s == null) return;
        getContext().getSharedPreferences(LAYOUT_PREFS, Context.MODE_PRIVATE)
                .edit().putString(LAYOUT_KEY, s).apply();
        Toast.makeText(getContext(), "Layout saved", Toast.LENGTH_SHORT).show();
    }

    // ==================================================================
    // Edit mode
    // ==================================================================
    private void createGearView() {
        gearView = new TextView(getContext());
        gearView.setText("Edit");
        gearView.setTextColor(Color.WHITE);
        gearView.setTextSize(12);
        gearView.setPadding(dpToPx(10), dpToPx(5), dpToPx(10), dpToPx(5));
        gearView.setBackgroundColor(0x66000000);
        gearView.setAlpha(0.45f);
        gearView.setClickable(false);
        gearView.setFocusable(false);
        RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        lp.addRule(RelativeLayout.ALIGN_PARENT_LEFT);
        lp.topMargin = dpToPx(8);
        lp.leftMargin = dpToPx(8);
        addView(gearView, lp);
    }

    private boolean isGearHit(float x, float y) {
        if (gearView == null || gearView.getVisibility() != View.VISIBLE) return false;
        RectF r = boundsOf(gearView);
        float slack = dpToPx(8);
        return x >= r.left - slack && x <= r.right + slack && y >= r.top - slack && y <= r.bottom + slack;
    }

    private void releaseAllInputs() {
        for (Integer id : new ArrayList<>(pointerStates.keySet())) {
            releasePointer(id);
        }
        pointerStates.clear();
        resetJoystick(findViewById(R.id.left_analog));
        resetJoystick(findViewById(R.id.right_analog));
        leftJoyPointerId = -1;
        rightJoyPointerId = -1;
        if (hatX != 0 || hatY != 0) {
            hatX = 0;
            hatY = 0;
            SDLControllerManager.onNativeHat(virtualDeviceId, 0, 0, 0);
        }
        updateDpadVisual(0, 0);
    }

    private void enterEditMode() {
        if (editMode) return;
        releaseAllInputs();
        editSnapshot = toJson();
        editMode = true;
        selected = null;
        dragging = false;
        panelGesture = false;
        if (gearView != null) gearView.setVisibility(View.GONE);
        showPanel();
        applyAll();
        invalidate();
    }

    private void exitEditMode(boolean save) {
        if (!editMode) return;
        if (save) {
            saveLayout();
        } else {
            applyJson(editSnapshot);
        }
        editMode = false;
        selected = null;
        dragging = false;
        panelGesture = false;
        if (editPanel != null) {
            removeView(editPanel);
            editPanel = null;
        }
        if (gearView != null) gearView.setVisibility(View.VISIBLE);
        applyAll();
        invalidate();
    }

    private Item hitTestItems(float x, float y) {
        Item best = null;
        float bestArea = Float.MAX_VALUE;
        float slack = dpToPx(6);
        for (Item it : items) {
            if (it.view == null || it.view.getVisibility() != View.VISIBLE) continue;
            RectF r = boundsOf(it.view);
            if (x >= r.left - slack && x <= r.right + slack
                    && y >= r.top - slack && y <= r.bottom + slack) {
                float area = r.width() * r.height();
                if (area <= bestArea) {
                    best = it;
                    bestArea = area;
                }
            }
        }
        return best;
    }

    private boolean handleEditTouch(MotionEvent e) {
        int a = e.getActionMasked();
        float x = e.getX();
        float y = e.getY();
        if (a == MotionEvent.ACTION_DOWN) {
            selected = hitTestItems(x, y);
            dragging = selected != null;
            lastTouchX = x;
            lastTouchY = y;
            refreshPanel();
            invalidate();
        } else if (a == MotionEvent.ACTION_MOVE && dragging && selected != null) {
            float d = density();
            selected.dx += (x - lastTouchX) / d;
            selected.dy += (y - lastTouchY) / d;
            lastTouchX = x;
            lastTouchY = y;
            applyGeometry(selected);
            invalidate();
        } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            dragging = false;
        }
        return true;
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (editMode && selected != null && selected.view != null
                && selected.view.getVisibility() == View.VISIBLE) {
            if (highlightPaint == null) {
                highlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                highlightPaint.setStyle(Paint.Style.STROKE);
                highlightPaint.setColor(0xFFFFEB3B);
                highlightPaint.setStrokeWidth(dpToPx(2));
            }
            canvas.drawRect(boundsOf(selected.view), highlightPaint);
        }
    }

    // ------------------------------------------------------------------
    // Edit panel (built in code so no extra XML is needed)
    // ------------------------------------------------------------------
    private Button smallButton(String text, View.OnClickListener l) {
        Button b = new Button(getContext());
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dpToPx(4);
        b.setLayoutParams(lp);
        return b;
    }

    private SeekBar addSeekRow(LinearLayout parent, String label, int max, final boolean isSize) {
        Context c = getContext();
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView tv = new TextView(c);
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(12);
        row.addView(tv, new LinearLayout.LayoutParams(dpToPx(62), ViewGroup.LayoutParams.WRAP_CONTENT));

        SeekBar sb = new SeekBar(c);
        sb.setMax(max);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser || selected == null) return;
                if (isSize) {
                    selected.scale = 0.5f + progress / 100f;
                } else {
                    selected.alpha = 0.1f + progress / 100f;
                }
                applyGeometry(selected);
                invalidate();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) { }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) { }
        });
        row.addView(sb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        parent.addView(row);
        return sb;
    }

    private void showPanel() {
        Context c = getContext();
        LinearLayout p = new LinearLayout(c);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setBackgroundColor(0xE6202020);
        p.setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6));
        p.setClickable(true);

        titleTv = new TextView(c);
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(13);
        p.addView(titleTv);

        sizeSb = addSeekRow(p, "Size", 150, true);
        alphaSb = addSeekRow(p, "Opacity", 90, false);

        // Shape + color (buttons only)
        styleRow = new LinearLayout(c);
        styleRow.setOrientation(LinearLayout.HORIZONTAL);
        styleRow.setGravity(Gravity.CENTER_VERTICAL);
        String[] shapeNames = {"Circle", "Rounded", "Square"};
        for (int i = 0; i < 3; i++) {
            final int shapeId = i;
            styleRow.addView(smallButton(shapeNames[i], new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (selected == null || !selected.styleable) return;
                    selected.shape = shapeId;
                    applyBackground(selected);
                    invalidate();
                }
            }));
        }
        for (int i = 0; i < SWATCHES.length; i++) {
            final int rgb = SWATCHES[i];
            Button sw = new Button(c);
            sw.setBackgroundColor(0xFF000000 | rgb);
            sw.setMinWidth(0);
            sw.setMinimumWidth(0);
            sw.setMinHeight(0);
            sw.setMinimumHeight(0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dpToPx(26), dpToPx(26));
            lp.leftMargin = dpToPx(4);
            sw.setLayoutParams(lp);
            sw.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (selected == null || !selected.styleable) return;
                    selected.color = rgb;
                    applyBackground(selected);
                    invalidate();
                }
            });
            styleRow.addView(sw);
        }
        p.addView(styleRow);

        // Actions
        LinearLayout actions = new LinearLayout(c);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, dpToPx(4), 0, 0);

        hideBtn = smallButton("Hide", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (selected == null) return;
                if (selected.extra) {
                    removeExtra(selected);
                    selected = null;
                } else {
                    selected.hidden = !selected.hidden;
                    applyGeometry(selected);
                }
                refreshPanel();
                invalidate();
            }
        });
        actions.addView(hideBtn);
        actions.addView(smallButton("Add", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAddDialog();
            }
        }));
        actions.addView(smallButton("Reset", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                resetToDefaults();
                selected = null;
                applyAll();
                refreshPanel();
                invalidate();
            }
        }));
        actions.addView(smallButton("Folder", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Context ctx = getContext();
                if (ctx instanceof SDLActivity) {
                    ((SDLActivity) ctx).checkAndPickFolder();
                }
            }
        }));
        actions.addView(smallButton("Cancel", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exitEditMode(false);
            }
        }));
        actions.addView(smallButton("Save", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exitEditMode(true);
            }
        }));
        p.addView(actions);

        RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(
                dpToPx(440), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        lp.addRule(RelativeLayout.CENTER_HORIZONTAL);
        lp.topMargin = dpToPx(4);
        addView(p, lp);
        editPanel = p;
        refreshPanel();
    }

    private void refreshPanel() {
        if (editPanel == null) return;
        if (selected == null) {
            titleTv.setText("Tap a control to select it, then drag to move");
            sizeSb.setEnabled(false);
            alphaSb.setEnabled(false);
            hideBtn.setEnabled(false);
            hideBtn.setText("Hide");
            styleRow.setVisibility(View.GONE);
            return;
        }
        titleTv.setText(selected.label + (selected.hidden ? " (hidden)" : ""));
        sizeSb.setEnabled(true);
        alphaSb.setEnabled(true);
        sizeSb.setProgress(Math.round((selected.scale - 0.5f) * 100f));
        alphaSb.setProgress(Math.round((selected.alpha - 0.1f) * 100f));
        hideBtn.setEnabled(true);
        hideBtn.setText(selected.extra ? "Delete" : (selected.hidden ? "Show" : "Hide"));
        styleRow.setVisibility(selected.styleable ? View.VISIBLE : View.GONE);
    }

    private void showAddDialog() {
        new AlertDialog.Builder(getContext())
                .setTitle("Add a button")
                .setItems(BTN_LABELS, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        Item it = createExtra(BTN_CODES[which]);
                        float d = density();
                        it.dx = (getWidth() / 2f) / d - 27.5f;
                        it.dy = (getHeight() / 2f) / d - 27.5f;
                        applyGeometry(it);
                        applyBackground(it);
                        selected = it;
                        refreshPanel();
                        invalidate();
                    }
                })
                .show();
    }
}
