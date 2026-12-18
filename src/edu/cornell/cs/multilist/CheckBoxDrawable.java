package edu.cornell.cs.multilist;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * A check box drawn as in the web app, bolder than the platform's: an unchecked box is a thick
 * outline, and a checked one is filled, with its check mark cut out so the background shows
 * through. It follows the checked state of the button that shows it, in one color.
 */
final class CheckBoxDrawable extends Drawable {
	/** The size of the drawable, the side of the box, its outline, and its corner radius, in dp. */
	private static final float SIZE = 32, BOX = 20, STROKE = 2.5f, CORNER = 3;
	/** The check mark, in fractions of the box's side, as in the web app's style sheet. */
	private static final float[] MARK = {0.14f, 0.44f, 0f, 0.65f, 0.5f, 1f, 1f, 0.16f, 0.8f, 0f, 0.43f, 0.62f};

	private final float density;
	private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint cut = new Paint(Paint.ANTI_ALIAS_FLAG);
	private boolean checked;

	/** A check box in color, for a screen with density pixels per dp. */
	CheckBoxDrawable(int color, float density) {
		this.density = density;
		outline.setStyle(Paint.Style.STROKE);
		outline.setStrokeWidth(STROKE * density);
		outline.setColor(color);
		fill.setColor(color);
		cut.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
	}

	@Override
	public void draw(Canvas canvas) {
		float side = BOX * density;
		float left = getBounds().exactCenterX() - side / 2, top = getBounds().exactCenterY() - side / 2;
		float inset = STROKE * density / 2;
		RectF box = new RectF(left + inset, top + inset, left + side - inset, top + side - inset);
		if (!checked) {
			canvas.drawRoundRect(box, CORNER * density, CORNER * density, outline);
			return;
		}
		// Cut the check mark out of the filled box in a layer of its own, leaving the background.
		int layer = canvas.saveLayer(left, top, left + side, top + side, null);
		box.inset(-inset, -inset);
		canvas.drawRoundRect(box, CORNER * density, CORNER * density, fill);
		float markSide = side * 0.62f, markLeft = left + (side - markSide) / 2, markTop = top + (side - markSide) / 2;
		Path mark = new Path();
		for (int i = 0; i < MARK.length; i += 2) {
			float x = markLeft + MARK[i] * markSide, y = markTop + MARK[i + 1] * markSide;
			if (i == 0) mark.moveTo(x, y);
			else mark.lineTo(x, y);
		}
		mark.close();
		canvas.drawPath(mark, cut);
		canvas.restoreToCount(layer);
	}

	@Override
	public boolean isStateful() {
		return true;
	}

	@Override
	protected boolean onStateChange(int[] state) {
		boolean now = false;
		for (int value : state) if (value == android.R.attr.state_checked) now = true;
		if (now == checked) return false;
		checked = now;
		invalidateSelf();
		return true;
	}

	@Override public int getIntrinsicWidth() { return Math.round(SIZE * density); }
	@Override public int getIntrinsicHeight() { return Math.round(SIZE * density); }
	@Override public void setAlpha(int alpha) {}
	@Override public void setColorFilter(ColorFilter filter) {}
	@Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
