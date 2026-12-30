package com.hu.launcher;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.media.ExifInterface;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Crop screen for the half-black background. The left half of the screen shows the photo exactly as
 * it will be saved (drag to move, pinch or use the buttons to zoom); the right half holds the buttons.
 */
final class HalfEditor {
    interface Save { void onSave(PhotoView view); }

    /** Large enough to stay sharp when zoomed in, small enough for a 1-2 GB head unit. */
    static Bitmap load(File f) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int s = 1;
            while (o.outWidth / s > 4096 || o.outHeight / s > 4096
                    || (long) (o.outWidth / s) * (o.outHeight / s) > 8_000_000L) s *= 2;
            BitmapFactory.Options d = new BitmapFactory.Options();
            d.inSampleSize = s;
            return BitmapFactory.decodeFile(f.getPath(), d);
        } catch (RuntimeException | OutOfMemoryError e) { return null; }
    }

    /** Clockwise degrees a phone photo needs to be turned to stand upright. */
    static int rotation(File f) {
        try {
            switch (new ExifInterface(f.getPath()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                case ExifInterface.ORIENTATION_ROTATE_90: return 90;
                case ExifInterface.ORIENTATION_ROTATE_180: return 180;
                case ExifInterface.ORIENTATION_ROTATE_270: return 270;
                default: return 0;
            }
        } catch (Exception e) { return 0; }
    }

    static Dialog show(Activity a, Bitmap photo, int rotation, Save save) {
        final Dialog d = new Dialog(a, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        LinearLayout root = new LinearLayout(a);
        root.setBackgroundColor(0xFF000000);
        final PhotoView view = new PhotoView(a, photo, rotation);
        root.addView(view, new LinearLayout.LayoutParams(0, -1, 1));

        LinearLayout side = new LinearLayout(a);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setGravity(Gravity.CENTER);
        side.setPadding(Ui.dp(32), Ui.dp(16), Ui.dp(32), Ui.dp(16));
        TextView title = Ui.text(a, 26, Ui.TEXT, Ui.MEDIUM);
        title.setText("Move and crop");
        title.setGravity(Gravity.CENTER);
        side.addView(title, Ui.lp(-1, -2));
        TextView hint = Ui.text(a, 19, Ui.TEXT_2, Ui.REGULAR);
        hint.setText("Drag the photo to move it. This is how it will look.");
        hint.setGravity(Gravity.CENTER);
        side.addView(hint, Ui.lp(-1, -2));
        row(a, side, button(a, "Zoom out", false, v -> view.zoom(1 / 1.15f)), button(a, "Zoom in", false, v -> view.zoom(1.15f)));
        row(a, side, button(a, "Whole photo", false, v -> view.reset(false)), button(a, "Fill half", false, v -> view.reset(true)));
        row(a, side, button(a, "Turn", false, v -> view.turn()),
                button(a, corners(view.round), false, v -> {
                    view.setRound(!view.round);
                    ((TextView) v).setText(corners(view.round));
                }));
        row(a, side, button(a, "Cancel", false, v -> d.dismiss()), button(a, "Save", true, v -> { d.dismiss(); save.onSave(view); }));
        root.addView(side, new LinearLayout.LayoutParams(0, -1, 1));

        d.setContentView(root);
        d.show();
        return d;
    }

    private static String corners(boolean round) { return round ? "Corners: round" : "Corners: square"; }

    private static void row(Activity a, LinearLayout side, View one, View two) {
        LinearLayout r = new LinearLayout(a);
        r.addView(one, new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, -1, 1);
        l.leftMargin = Ui.dp(12);
        r.addView(two, l);
        LinearLayout.LayoutParams rl = Ui.lp(-1, Ui.dp(72));
        rl.topMargin = Ui.dp(12);
        side.addView(r, rl);
    }

    private static View button(Activity a, String label, boolean main, View.OnClickListener click) {
        TextView b = Ui.text(a, 21, main ? 0xFF000000 : Ui.TEXT, Ui.MEDIUM);
        b.setText(label);
        b.setGravity(Gravity.CENTER);
        b.setBackground(Ui.button(main ? Ui.SPOTIFY : Ui.RAISED, 20));
        b.setOnClickListener(click);
        return b;
    }

    static final class PhotoView extends View {
        private final Bitmap photo;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final Matrix m = new Matrix();
        private final ScaleGestureDetector pinch;
        private int rot, pointer = -1;
        private boolean round;
        private float scale, cx, cy, lastX, lastY; // cx, cy: photo centre in view pixels

        PhotoView(Activity a, Bitmap photo, int rot) {
            super(a);
            this.photo = photo;
            this.rot = rot;
            round = a.getSharedPreferences("home", 0).getBoolean("half_round", true);
            paint.setShader(new BitmapShader(photo, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
            pinch = new ScaleGestureDetector(a, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector g) {
                    zoomAt(g.getScaleFactor(), g.getFocusX(), g.getFocusY());
                    return true;
                }
            });
        }

        private float pw() { return rot % 180 == 0 ? photo.getWidth() : photo.getHeight(); }
        private float ph() { return rot % 180 == 0 ? photo.getHeight() : photo.getWidth(); }
        private float whole() { return Math.min(getWidth() / pw(), getHeight() / ph()); }
        private float fill() { return Math.max(getWidth() / pw(), getHeight() / ph()); }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) { reset(true); }

        void reset(boolean fill) {
            if (getWidth() == 0 || getHeight() == 0) return;
            scale = fill ? fill() : whole();
            cx = getWidth() / 2f;
            cy = getHeight() / 2f;
            settle();
        }

        void setRound(boolean on) {
            round = on;
            getContext().getSharedPreferences("home", 0).edit().putBoolean("half_round", on).apply();
            invalidate();
        }

        void turn() { rot = (rot + 90) % 360; reset(true); }

        void zoom(float by) { zoomAt(by, getWidth() / 2f, getHeight() / 2f); }

        private void zoomAt(float by, float x, float y) {
            float s = Math.max(whole(), Math.min(fill() * 6, scale * by));
            cx = x + (cx - x) * s / scale;
            cy = y + (cy - y) * s / scale;
            scale = s;
            settle();
        }

        /** No gap where the photo is larger than the frame; centred where it is smaller. */
        private void settle() {
            cx = keep(cx, pw() * scale, getWidth());
            cy = keep(cy, ph() * scale, getHeight());
            invalidate();
        }

        private static float keep(float c, float size, float frame) {
            if (size <= frame) return frame / 2f;
            return Math.max(frame - size / 2f, Math.min(size / 2f, c));
        }

        private void paint(Canvas c, float k) {
            m.reset();
            m.postTranslate(-photo.getWidth() / 2f, -photo.getHeight() / 2f);
            m.postRotate(rot);
            m.postScale(scale * k, scale * k);
            m.postTranslate(cx * k, cy * k);
            paint.getShader().setLocalMatrix(m);
            // The visible part of the photo; everything around it (and its corners) stays black.
            float hw = pw() * scale / 2f, hh = ph() * scale / 2f, radius = round ? Ui.dp(28) * k : 0;
            c.drawRoundRect(Math.max(0, cx - hw) * k, Math.max(0, cy - hh) * k,
                    Math.min(getWidth(), cx + hw) * k, Math.min(getHeight(), cy + hh) * k, radius, radius, paint);
        }

        @Override protected void onDraw(Canvas c) { paint(c, 1f); }

        @Override public boolean onTouchEvent(MotionEvent e) {
            pinch.onTouchEvent(e);
            int act = e.getActionMasked();
            int i = pointer < 0 ? -1 : e.findPointerIndex(pointer);
            if (act == MotionEvent.ACTION_DOWN) {
                follow(e, 0);
            } else if (act == MotionEvent.ACTION_POINTER_UP && i == e.getActionIndex()) {
                follow(e, i == 0 ? 1 : 0); // carry on with the finger that stays down
            } else if (act == MotionEvent.ACTION_MOVE && i >= 0) {
                if (!pinch.isInProgress()) {
                    cx += e.getX(i) - lastX;
                    cy += e.getY(i) - lastY;
                    settle();
                }
                lastX = e.getX(i);
                lastY = e.getY(i);
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                pointer = -1;
            }
            return true;
        }

        private void follow(MotionEvent e, int i) {
            pointer = e.getPointerId(i);
            lastX = e.getX(i);
            lastY = e.getY(i);
        }

        /** Saves a sw x sh picture: this view on the left half, black on the right. */
        boolean write(File dest, int sw, int sh) {
            File out = new File(dest.getPath() + ".tmp");
            try {
                Bitmap full = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(full);
                c.drawColor(0xFF000000);
                c.clipRect(0, 0, sw / 2, sh);
                paint(c, (sw / 2f) / getWidth());
                boolean ok;
                try (FileOutputStream o = new FileOutputStream(out)) { ok = full.compress(Bitmap.CompressFormat.JPEG, 93, o); }
                full.recycle();
                return ok && out.renameTo(dest); // the old picture stays until the new one is complete
            } catch (Exception | OutOfMemoryError e) {
                return false;
            } finally {
                out.delete();
            }
        }
    }

    private HalfEditor() { }
}
