package com.satlink.sharepro;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

/** يرسم رمز QR بالأسود على خلفية بيضاء (مع هامش هادئ حتى تقرأه الكاميرا بسهولة). */
public class QrView extends View {
    private final QrCode code;
    private final Paint dark = new Paint();

    public QrView(Context context, QrCode code) {
        super(context);
        this.code = code;
        dark.setColor(Color.BLACK);
        dark.setAntiAlias(false);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        setMeasuredDimension(w, w);
    }

    @Override protected void onDraw(Canvas canvas) {
        canvas.drawColor(Color.WHITE);
        int quiet = 4;
        int cells = code.size + quiet * 2;
        float cell = Math.min(getWidth(), getHeight()) / (float) cells;
        for (int y = 0; y < code.size; y++)
            for (int x = 0; x < code.size; x++)
                if (code.get(x, y)) {
                    float l = (x + quiet) * cell, t = (y + quiet) * cell;
                    canvas.drawRect(l, t, l + cell + 0.5f, t + cell + 0.5f, dark);
                }
    }
}
