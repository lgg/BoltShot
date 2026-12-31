package com.lgg.boltshot.receiver;

import android.app.Activity;
import android.content.ClipDescription;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Build;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.view.DragAndDropPermissions;
import android.view.DragEvent;
import android.view.Gravity;
import android.widget.TextView;
import java.io.InputStream;

/** Independent receiving APK: no storage permission, so only a real granted URI can be decoded. */
public final class DropReceiverActivity extends Activity {
    private int received = 0;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (getIntent().getBooleanExtra("rich", false) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setupRichReceiver(getIntent().getBooleanExtra("accept", true));
            return;
        }
        TextView target = new TextView(this);
        target.setGravity(Gravity.CENTER);
        target.setTextSize(24);
        target.setText("DROP TARGET READY");
        target.setBackgroundColor(Color.rgb(220, 235, 250));
        setContentView(target);
        target.setOnDragListener((view, event) -> {
            switch (event.getAction()) {
                case DragEvent.ACTION_DRAG_STARTED:
                    return event.getClipDescription() != null &&
                        event.getClipDescription().hasMimeType("image/*");
                case DragEvent.ACTION_DRAG_ENTERED:
                case DragEvent.ACTION_DRAG_LOCATION:
                case DragEvent.ACTION_DRAG_EXITED:
                    return true;
                case DragEvent.ACTION_DROP:
                    DragAndDropPermissions permission = requestDragAndDropPermissions(event);
                    if (permission == null || event.getClipData() == null) {
                        target.setText("DROP URI PERMISSION MISSING");
                        return false;
                    }
                    try (InputStream input = getContentResolver().openInputStream(event.getClipData().getItemAt(0).getUri())) {
                        Bitmap bitmap = BitmapFactory.decodeStream(input);
                        if (bitmap == null) {
                            target.setText("DROP IMAGE UNREADABLE");
                            return false;
                        }
                        boolean valid = bitmap.getWidth() == 48 && bitmap.getHeight() == 32 &&
                            bitmap.getPixel(0, 0) == Color.MAGENTA;
                        bitmap.recycle();
                        if (!valid) {
                            target.setText("DROP IMAGE CONTENT MISMATCH");
                            return false;
                        }
                        if (!getIntent().getBooleanExtra("accept", true)) {
                            target.setText("DROP IMAGE REJECTED");
                            return false;
                        }
                        received++;
                        target.setText("RECEIVED " + received + " 48x32");
                        return true;
                    } catch (Exception error) {
                        target.setText("DROP READ FAILED " + error.getClass().getSimpleName());
                        return false;
                    } finally {
                        permission.release();
                    }
                case DragEvent.ACTION_DRAG_ENDED: return true;
                default: return false;
            }
        });
    }
    @android.annotation.TargetApi(31)
    private void setupRichReceiver(boolean accepts) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(24, 80, 24, 24);
        TextView status = new TextView(this);
        status.setText("RICH RECEIVER READY");
        status.setTextSize(20);
        final boolean hideCaret = getIntent().getBooleanExtra("hideCaret", false);
        final boolean hidePaste = getIntent().getBooleanExtra("hidePaste", false);
        EditText editor = new EditText(this) {
            @Override public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(info);
                if (hideCaret) {
                    info.setTextSelection(-1, -1);
                    info.setShowingHintText(false);
                    info.setText(null);
                }
                if (hidePaste) info.removeAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE);
            }
        };
        editor.setHint("IMAGE EDITOR");
        editor.setContentDescription("Controlled image editor");
        editor.setMinLines(2);
        // Keep the receiver's focused editor visible and deterministic in the emulator.
        boolean keyboard = getIntent().getBooleanExtra("keyboard", false);
        editor.setShowSoftInputOnFocus(keyboard);
        if (keyboard) getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        layout.addView(status);
        layout.addView(editor);
        setContentView(layout);
        editor.setOnReceiveContentListener(new String[]{"image/*"}, (view, payload) -> {
            if (!accepts) {
                status.setText("RICH IMAGE REJECTED");
                return payload;
            }
            if (payload.getClip().getItemCount() != 1 || payload.getClip().getItemAt(0).getUri() == null) {
                status.setText("RICH URI MISSING");
                return payload;
            }
            try (InputStream input = getContentResolver().openInputStream(payload.getClip().getItemAt(0).getUri())) {
                Bitmap bitmap = BitmapFactory.decodeStream(input);
                if (bitmap == null) {
                    status.setText("RICH IMAGE UNREADABLE");
                    return payload;
                }
                boolean valid = bitmap.getWidth() == 48 && bitmap.getHeight() == 32 &&
                    bitmap.getPixel(0, 0) == Color.MAGENTA;
                bitmap.recycle();
                if (!valid) {
                    status.setText("RICH IMAGE CONTENT MISMATCH");
                    return payload;
                }
                received++;
                status.setText("RICH RECEIVED " + received + " 48x32");
                return null;
            } catch (Exception error) {
                status.setText("RICH READ FAILED " + error.getClass().getSimpleName());
                return payload;
            }
        });
        if (getIntent().getBooleanExtra("customPopup", false)) {
            editor.setOnLongClickListener(view -> {
                // App-defined popup, deliberately without android:id/paste or a MenuItem class.
                int densityWidth = (int) (140 * getResources().getDisplayMetrics().density);
                int densityHeight = (int) (48 * getResources().getDisplayMetrics().density);
                TextView paste = new TextView(this);
                paste.setText("Paste");
                paste.setGravity(Gravity.CENTER);
                paste.setTextSize(18);
                paste.setTextColor(Color.WHITE);
                paste.setBackgroundColor(Color.DKGRAY);
                android.widget.PopupWindow popup = new android.widget.PopupWindow(paste, densityWidth, densityHeight, false);
                paste.setOnClickListener(v -> {
                    popup.dismiss();
                    editor.onTextContextMenuItem(android.R.id.paste);
                });
                popup.showAsDropDown(editor, 0, -editor.getHeight() - densityHeight);
                return true;
            });
        }
        editor.requestFocus();
        editor.setSelection(0);
    }
}
