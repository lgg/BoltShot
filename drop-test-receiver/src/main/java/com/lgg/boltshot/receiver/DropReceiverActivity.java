package com.lgg.boltshot.receiver;

import android.app.Activity;
import android.content.ClipDescription;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Bundle;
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
}
