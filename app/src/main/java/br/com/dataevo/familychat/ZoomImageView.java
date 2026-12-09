package br.com.dataevo.familychat;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;
import java.util.Locale;

public class ZoomImageView extends ImageView {
    private static final float MIN_ZOOM=1.0f;
    private static final float MAX_ZOOM=4.0f;
    private static final float DOUBLE_TAP_ZOOM=2.5f;

    private final Matrix matrix=new Matrix();
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private float baseScale=1.0f;
    private float currentZoom=1.0f;
    private Runnable onZoomChanged;

    public ZoomImageView(Context context){
        super(context);
        setScaleType(ScaleType.MATRIX);
        scaleDetector=new ScaleGestureDetector(context,new ScaleGestureDetector.SimpleOnScaleGestureListener(){
            @Override public boolean onScale(ScaleGestureDetector detector){
                applyZoom(currentZoom*detector.getScaleFactor(),detector.getFocusX(),detector.getFocusY());
                return true;
            }
        });
        gestureDetector=new GestureDetector(context,new GestureDetector.SimpleOnGestureListener(){
            @Override public boolean onDown(MotionEvent e){return true;}
            @Override public boolean onDoubleTap(MotionEvent e){
                float target=currentZoom>1.05f?MIN_ZOOM:DOUBLE_TAP_ZOOM;
                applyZoom(target,e.getX(),e.getY());
                return true;
            }
            @Override public boolean onScroll(MotionEvent e1,MotionEvent e2,float distanceX,float distanceY){
                if(currentZoom<=1.01f)return false;
                matrix.postTranslate(-distanceX,-distanceY);
                clampTranslation();
                setImageMatrix(matrix);
                return true;
            }
        });
    }

    public void setOnZoomChanged(Runnable listener){this.onZoomChanged=listener;}

    @Override public void setImageBitmap(Bitmap bm){
        super.setImageBitmap(bm);
        resetZoom();
    }

    @Override protected void onSizeChanged(int w,int h,int oldw,int oldh){
        super.onSizeChanged(w,h,oldw,oldh);
        if(w>0&&h>0)resetZoom();
    }

    @Override public boolean onTouchEvent(MotionEvent event){
        boolean handled=scaleDetector.onTouchEvent(event);
        if(!scaleDetector.isInProgress())handled=gestureDetector.onTouchEvent(event)||handled;
        if(event.getActionMasked()==MotionEvent.ACTION_UP&&!scaleDetector.isInProgress())performClick();
        return handled||super.onTouchEvent(event);
    }

    @Override public boolean performClick(){return super.performClick();}

    public void zoomIn(){
        float next=Math.min(MAX_ZOOM,currentZoom<1.5f?2.0f:currentZoom<2.5f?3.0f:4.0f);
        applyZoom(next,getWidth()/2f,getHeight()/2f);
    }

    public void zoomOut(){
        float next=Math.max(MIN_ZOOM,currentZoom>3.0f?3.0f:currentZoom>2.0f?2.0f:1.0f);
        applyZoom(next,getWidth()/2f,getHeight()/2f);
    }

    public void resetZoom(){
        Drawable d=getDrawable();
        int vw=getWidth(),vh=getHeight();
        if(d==null||vw<=0||vh<=0){
            currentZoom=MIN_ZOOM;
            notifyZoom();
            return;
        }
        int dw=d.getIntrinsicWidth(),dh=d.getIntrinsicHeight();
        if(dw<=0||dh<=0){
            currentZoom=MIN_ZOOM;
            notifyZoom();
            return;
        }
        baseScale=Math.min((float)vw/dw,(float)vh/dh);
        currentZoom=MIN_ZOOM;
        matrix.reset();
        matrix.postScale(baseScale,baseScale);
        matrix.postTranslate((vw-dw*baseScale)/2f,(vh-dh*baseScale)/2f);
        setImageMatrix(matrix);
        notifyZoom();
    }

    public String currentZoomLabel(){
        float rounded=Math.round(currentZoom*10f)/10f;
        if(Math.abs(rounded-Math.round(rounded))<0.05f)return String.format(Locale.ROOT,"%dx",Math.round(rounded));
        return String.format(Locale.ROOT,"%.1fx",rounded);
    }

    private void applyZoom(float targetZoom,float focusX,float focusY){
        Drawable d=getDrawable();
        if(d==null||getWidth()<=0||getHeight()<=0)return;
        float clamped=Math.max(MIN_ZOOM,Math.min(MAX_ZOOM,targetZoom));
        if(clamped<=1.01f){
            resetZoom();
            return;
        }
        float factor=clamped/currentZoom;
        currentZoom=clamped;
        matrix.postScale(factor,factor,focusX,focusY);
        clampTranslation();
        setImageMatrix(matrix);
        notifyZoom();
    }

    private void clampTranslation(){
        Drawable d=getDrawable();
        if(d==null)return;
        RectF rect=new RectF(0,0,d.getIntrinsicWidth(),d.getIntrinsicHeight());
        matrix.mapRect(rect);
        int vw=getWidth(),vh=getHeight();
        float dx=0f,dy=0f;
        if(rect.width()<=vw)dx=(vw-rect.width())/2f-rect.left;
        else if(rect.left>0)dx=-rect.left;
        else if(rect.right<vw)dx=vw-rect.right;
        if(rect.height()<=vh)dy=(vh-rect.height())/2f-rect.top;
        else if(rect.top>0)dy=-rect.top;
        else if(rect.bottom<vh)dy=vh-rect.bottom;
        if(dx!=0f||dy!=0f)matrix.postTranslate(dx,dy);
    }

    private void notifyZoom(){
        if(onZoomChanged!=null)onZoomChanged.run();
    }
}
