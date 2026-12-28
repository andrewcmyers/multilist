package edu.cornell.cs.multilist;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * The icon of a toggle in the list's top row, drawn in lines of one color, as in the web app:
 * for EXPAND, four arrows pointing out diagonally from the center; for COMPLETED, a checked box.
 */
final class ToggleIconDrawable extends Drawable {
	/** What an icon shows. */
	enum Kind { EXPAND, COMPLETED }

	/** The size of the drawable, in dp, and of the grid of 24 units that the lines are drawn on. */
	private static final float SIZE = 30, UNITS = 24, STROKE = 2.5f;

	private final Kind kind;
	private final float density;
	private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);

	/** An icon showing kind in color, for a screen with density pixels per dp. */
	ToggleIconDrawable(Kind kind, int color, float density) {
		this.kind = kind;
		this.density = density;
		line.setStyle(Paint.Style.STROKE);
		line.setStrokeCap(Paint.Cap.ROUND);
		line.setStrokeJoin(Paint.Join.ROUND);
		line.setColor(color);
	}

	@Override
	public void draw(Canvas canvas) {
		float scale = SIZE * density / UNITS;
		int saved = canvas.save();
		canvas.translate(getBounds().exactCenterX() - UNITS * scale / 2, getBounds().exactCenterY() - UNITS * scale / 2);
		canvas.scale(scale, scale);
		line.setStrokeWidth(STROKE);
		if (kind == Kind.EXPAND) {
			// Each arrow runs from near the center to a corner, where its head is.
			Path arrows = new Path();
			float[][] corners = {{4, 4}, {20, 4}, {4, 20}, {20, 20}};
			for (float[] corner : corners) {
				float x = corner[0], y = corner[1];
				float dx = x < 12 ? 1 : -1, dy = y < 12 ? 1 : -1;
				arrows.moveTo(12 - 2 * dx, 12 - 2 * dy);
				arrows.lineTo(x, y);
				arrows.moveTo(x + 5 * dx, y);
				arrows.lineTo(x, y);
				arrows.lineTo(x, y + 5 * dy);
			}
			canvas.drawPath(arrows, line);
		} else {
			canvas.drawRoundRect(new RectF(4, 4, 20, 20), 2.5f, 2.5f, line);
			Path mark = new Path();
			mark.moveTo(8.5f, 12.5f);
			mark.lineTo(11, 15);
			mark.lineTo(15.5f, 9.5f);
			canvas.drawPath(mark, line);
		}
		canvas.restoreToCount(saved);
	}

	@Override public int getIntrinsicWidth() { return Math.round(SIZE * density); }
	@Override public int getIntrinsicHeight() { return Math.round(SIZE * density); }
	@Override public void setAlpha(int alpha) {}
	@Override public void setColorFilter(ColorFilter filter) {}
	@Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
