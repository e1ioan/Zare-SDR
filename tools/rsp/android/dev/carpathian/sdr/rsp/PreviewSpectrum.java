// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.rsp;
import android.content.Context;
import android.graphics.*;
import android.view.View;
/** Foreground diagnostic spectrum; relative dBFS, not calibrated RF power. */
final class PreviewSpectrum extends View {
    private float[] bins=new float[1024]; private long center=100000000;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    PreviewSpectrum(Context c){super(c);java.util.Arrays.fill(bins,-140);setMinimumHeight(230);}
    void update(float[] values,long hz){bins=values;center=hz;invalidate();}
    @Override protected void onDraw(Canvas c){super.onDraw(c);c.drawColor(Color.rgb(15,20,27));float w=getWidth(),h=getHeight()-35;paint.setTextSize(22);paint.setStrokeWidth(1);
        for(int db=0;db>=-120;db-=30){float y=-db*h/120;paint.setColor(Color.DKGRAY);c.drawLine(0,y,w,y,paint);paint.setColor(Color.LTGRAY);c.drawText(db+"",3,Math.max(22,y),paint);}
        Path path=new Path();for(int i=0;i<1024;i++){float x=i*w/1023,y=Math.max(0,Math.min(h,-bins[i]*h/120));if(i==0)path.moveTo(x,y);else path.lineTo(x,y);}
        paint.setStyle(Paint.Style.STROKE);paint.setColor(Color.CYAN);c.drawPath(path,paint);paint.setStyle(Paint.Style.FILL);paint.setColor(Color.WHITE);
        c.drawText(String.format(java.util.Locale.ROOT,"%.3f       %.3f       %.3f MHz",(center-1000000)/1e6,center/1e6,(center+1000000)/1e6),5,getHeight()-8,paint);
    }
}
