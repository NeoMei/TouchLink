package com.touchlink.example;

import android.content.ClipData;
import android.content.ClipDescription;
import android.os.Build;
import android.text.InputType;
import android.text.Spanned;
import android.text.method.PasswordTransformationMethod;
import android.view.ContentInfo;
import android.widget.EditText;

import java.util.function.BooleanSupplier;

/** Receiver-side opt-in for an app-owned, non-sensitive, plain-text notes field.
 * Requires Android 12L or later. The app owns the form policy and the view.
 */
public final class PlainTextDrop {
    private PlainTextDrop() {}

    /** Call during view setup, before a drag begins. Never replaces an existing content receiver. */
    public static boolean install(EditText field, BooleanSupplier mayReceive) {
        if (Build.VERSION.SDK_INT < 32 || mayReceive == null || !ordinary(field)
                || field.getReceiveContentMimeTypes() != null) return false;

        field.setOnReceiveContentListener(new String[]{ClipDescription.MIMETYPE_TEXT_PLAIN},
            (view, content) -> {
                if (content.getSource() != ContentInfo.SOURCE_DRAG_AND_DROP) return content;

                // Consume a rejected drop without passing it to EditText for insertion.
                if (!mayReceive.getAsBoolean() || !ordinary(field) || !field.isShown()
                        || !field.hasWindowFocus() || !field.isFocused() || !field.isEnabled()
                        || !field.isAttachedToWindow() || field.length() != 0) return null;
                ClipData clip = content.getClip();
                if (clip.getItemCount() != 1 || clip.getDescription().getMimeTypeCount() != 1
                        || !ClipDescription.MIMETYPE_TEXT_PLAIN.equals(clip.getDescription().getMimeType(0))) {
                    return null;
                }
                ClipData.Item item = clip.getItemAt(0);
                CharSequence text = item.getText();
                if (text == null || text.length() == 0 || text instanceof Spanned
                        || item.getUri() != null || item.getIntent() != null || item.getHtmlText() != null) {
                    return null;
                }
                // Leave insertion, length limits and InputFilters to the platform editor.
                return content;
            });
        return true;
    }

    private static boolean ordinary(EditText field) {
        int type = field.getInputType();
        return (type & InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT
                && (type & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_NORMAL
                && field.onCheckIsTextEditor() && field.getKeyListener() != null
                && !(field.getTransformationMethod() instanceof PasswordTransformationMethod)
                && (Build.VERSION.SDK_INT < 34 || !field.isAccessibilityDataSensitive());
    }
}
