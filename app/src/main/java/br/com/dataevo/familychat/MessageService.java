package br.com.dataevo.familychat;
import android.app.*;
import android.content.*;
import android.graphics.Color;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import org.json.*;

public class MessageService extends Service {
    volatile boolean running;volatile String serviceSession="";Thread worker; final Handler main=new Handler(Looper.getMainLooper());View overlay;WindowManager wm;
    private static MessageService active;
    private final java.util.concurrent.ExecutorService reminders=java.util.concurrent.Executors.newSingleThreadExecutor();
    private long generation=0,overlayTarget=-1,overlayMid=0;
    private final java.util.Set<Long> quickSending=new java.util.HashSet<>();
    private final Runnable recheck=()->checkPending(0);
    static void foreground(){MessageService s=active;if(s!=null){s.generation++;s.main.removeCallbacks(s.recheck);s.removeOverlay();}}
    static void background(){MessageService s=active;if(s!=null)s.scheduleRecheck(1500);}
    static void sent(long target){MessageService s=active;if(s!=null){s.generation++;if(s.overlayTarget==target)s.removeOverlay();s.scheduleRecheck(1500);}}
    boolean canAlert(){return running&&!serviceSession.isEmpty()&&serviceSession.equals(Api.token(this))&&!MainActivity.visible&&Api.prefs(this).getBoolean("background",false)&&Settings.canDrawOverlays(this)&&!getSystemService(KeyguardManager.class).isKeyguardLocked()&&getSystemService(PowerManager.class).isInteractive();}
    String dismissedKey(){return "dismissed_requests_"+Api.prefs(this).getLong("uid",0);}
    boolean dismissed(long id){return Api.prefs(this).getStringSet(dismissedKey(),java.util.Collections.emptySet()).contains(Long.toString(id));}
    String alertKey(long id){return "request_alert_"+Api.prefs(this).getLong("uid",0)+"_"+id;}
    int shown(long id){return Api.prefs(this).getInt(alertKey(id)+"_count",0);}
    long nextAlert(long id){return Api.prefs(this).getLong(alertKey(id)+"_next",0);}
    boolean repeatEnabled(){return Api.repeatRequests(this);}
    void scheduleRecheck(long delay){
        main.removeCallbacks(recheck);
        if(running&&!MainActivity.visible&&repeatEnabled())main.postDelayed(recheck,delay);
    }
    void snoozeRequest(long id){
        Api.prefs(this).edit().putLong(alertKey(id)+"_next",System.currentTimeMillis()+ReminderPolicy.SNOOZE_MS).apply();
        removeOverlay();scheduleRecheck(ReminderPolicy.SNOOZE_MS);
    }
    void checkPending(long onlyId){
        if(!canAlert()||overlay!=null||(onlyId==0&&!repeatEnabled()))return;
        final long ticket=++generation;final String session=Api.token(this);
        reminders.execute(()->{try{
            JSONArray pending=Api.callSession(this,"/v1/pending-replies",null,session).getJSONArray("pending");
            E2eeStore.decryptArrayInPlace(this,pending);
            main.post(()->{if(ticket!=generation||!canAlert()||overlay!=null||!session.equals(Api.token(this)))return;
                long now=System.currentTimeMillis(),wait=Long.MAX_VALUE;
                for(int i=0;i<pending.length();i++){
                    JSONObject e=pending.optJSONObject(i);if(e==null)continue;long id=e.optLong("id");
                    if((onlyId!=0&&onlyId!=id)||dismissed(id))continue;
                    int count=shown(id);long next=nextAlert(id);
                    if(ReminderPolicy.eligible(count,next,now,repeatEnabled())){showOverlay(e);return;}
                    long delay=ReminderPolicy.delay(count,next,now,repeatEnabled());if(delay>0)wait=Math.min(wait,delay);
                }
                if(wait!=Long.MAX_VALUE)scheduleRecheck(wait);
            });
        }catch(Exception ignored){}});
    }
    static final String CONNECTION="connection",NORMAL="messages",IMPORTANT="important";
    Bitmap notificationLogo;
    Bitmap notificationLogo(){
        if(notificationLogo==null){BitmapFactory.Options options=new BitmapFactory.Options();options.inSampleSize=2;notificationLogo=BitmapFactory.decodeResource(getResources(),R.drawable.familychat_brand,options);}
        return notificationLogo;
    }
    @Override public IBinder onBind(Intent i){return null;}
    @Override public void onCreate(){super.onCreate();active=this;NotificationManager nm=getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CONNECTION,"Conexão de mensagens",NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(NORMAL,"Mensagens",NotificationManager.IMPORTANCE_DEFAULT));
        NotificationChannel urgent=new NotificationChannel(IMPORTANT,"Solicitações de resposta",NotificationManager.IMPORTANCE_HIGH);urgent.enableVibration(true);urgent.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);nm.createNotificationChannel(urgent);
    }
    PendingIntent open(JSONObject e){long mid=e.optLong("id"),dest=e.optLong("target")==0?0:e.optLong("sender"),uid=Api.prefs(this).getLong("uid",0);Intent i=new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP);if(mid>0)i.setData(android.net.Uri.parse("familychat://message/"+uid+"/"+mid)).putExtra("uid",uid).putExtra("target",dest).putExtra("reply",mid).putExtra("name",dest==0?"Família":e.optString("sender_name"));return PendingIntent.getActivity(this,(int)(mid&0x7fffffff),i,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);}
    static final String QUICK_ACTION="br.com.dataevo.familychat.QUICK_REPLY";
    PendingIntent quickIntent(JSONObject e,int index){
        long mid=e.optLong("id"),dest=e.optLong("target")==0?0:e.optLong("sender"),uid=Api.prefs(this).getLong("uid",0);
        Intent i=new Intent(this,MessageService.class).setAction(QUICK_ACTION).setData(android.net.Uri.parse("familychat://quick/"+uid+"/"+mid+"/"+index))
            .putExtra("uid",uid).putExtra("mid",mid).putExtra("dest",dest).putExtra("index",index);
        return PendingIntent.getService(this,0,i,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
    }
    Notification.Action quickAction(JSONObject e,int index){
        Notification.Action.Builder b=new Notification.Action.Builder(null,QuickReplies.OPTIONS[index],quickIntent(e,index));
        if(Build.VERSION.SDK_INT>=31)b.setAuthenticationRequired(true);
        return b.build();
    }
    void sendQuick(long uid,long mid,long dest,int index){
        if(uid<=0||uid!=Api.prefs(this).getLong("uid",0)||mid<=0||dest<0||!QuickReplies.valid(index)||quickSending.contains(mid))return;
        if(getSystemService(KeyguardManager.class).isKeyguardLocked()){Toast.makeText(this,"Desbloqueie para responder",Toast.LENGTH_SHORT).show();return;}
        final String session=Api.token(this);if(session.isEmpty())return;
        quickSending.add(mid);
        reminders.execute(()->{
            String feedback;boolean done=false;
            try{
                JSONObject base=Api.obj("target",dest,"body",QuickReplies.OPTIONS[index],"important",false,"client_id",QuickReplies.clientId(mid,index),"reply",mid,"quick_reply",true);
                E2eeStore.PreparedPayload prep=E2eeStore.prepareSendPayload(this,session,uid,base);
                Api.callSession(this,"/v1/send",prep.wirePayload,session);
                done=true;feedback="Resposta enviada";
            }
            catch(Exception ex){if(ex instanceof Api.Failure&&((Api.Failure)ex).status==409){done=true;feedback="Pedido já respondido";}else feedback="Não foi possível enviar a resposta. Tente novamente.";}
            final boolean resolved=done;final String message=feedback;
            main.post(()->{quickSending.remove(mid);if(!session.equals(Api.token(this)))return;
                if(resolved){generation++;if(overlayMid==mid)removeOverlay();getSystemService(NotificationManager.class).cancel(notificationId(mid));scheduleRecheck(1500);}
                Toast.makeText(this,message,Toast.LENGTH_SHORT).show();
            });
        });
    }
    int notificationId(long mid){return (int)(mid%2147483600)+10;}
    @Override public int onStartCommand(Intent i,int flags,int id){
        final String session=Api.token(this);
        if(session.isEmpty()||!Api.prefs(this).getBoolean("background",false)){stopSelf();return START_NOT_STICKY;}
        Notification n=new Notification.Builder(this,CONNECTION).setSmallIcon(R.drawable.ic_familychat_notification).setLargeIcon(notificationLogo()).setColor(0xff7626c9).setContentTitle("FamilyChat conectado").setContentText("Toque para abrir ou desativar a conexão").setContentIntent(open(new JSONObject())).setOngoing(true).setVisibility(Notification.VISIBILITY_SECRET).build();startForeground(1,n);
        if(!running||!session.equals(serviceSession)){if(worker!=null)worker.interrupt();generation++;removeOverlay();serviceSession=session;running=true;worker=new Thread(()->loop(session),"FamilyChatMessages");worker.start();scheduleRecheck(1500);}
        if(i!=null&&QUICK_ACTION.equals(i.getAction()))sendQuick(i.getLongExtra("uid",0),i.getLongExtra("mid",0),i.getLongExtra("dest",-1),i.getIntExtra("index",-1));
        return START_NOT_STICKY;
    }
    boolean currentSession(String session){return running&&session.equals(serviceSession)&&session.equals(Api.token(this));}
    void loop(String session){long cursor=Api.prefs(this).getLong("cursor",0);long delay=1000;
        while(currentSession(session)&&!Thread.currentThread().isInterrupted()){
            try{Outbox.kick(this);JSONArray a=Api.callSession(this,"/v1/events?after="+cursor,null,session).getJSONArray("events");JSONArray ids=new JSONArray();
                if(!currentSession(session))return;
                long next=cursor;
                for(int i=0;i<a.length();i++){JSONObject e=a.getJSONObject(i);long mid=e.getLong("id");ids.put(mid);if(!MainActivity.visible)main.post(()->{if(currentSession(session)&&!MainActivity.visible)notifyMessage(e);});next=Math.max(next,mid);}
                if(ids.length()>0){Api.callSession(this,"/v1/ack",Api.obj("ids",ids,"seen",false),session);if(!currentSession(session)||!Api.saveCursor(this,session,next))return;cursor=next;}
                delay=1000;
            }catch(Exception e){if(e instanceof Api.Failure&&((Api.Failure)e).status==401){main.post(()->{if(currentSession(session)){Api.clearIfCurrent(this,session);stopSelf();}});return;}try{Thread.sleep(delay);}catch(InterruptedException x){return;}delay=Math.min(60000,delay*2);}
        }
    }
    void notifyMessage(JSONObject e){if(!running)return;boolean urgent=e.optInt("important")!=0;int id=notificationId(e.optLong("id"));
        Notification.Builder b=new Notification.Builder(this,urgent?IMPORTANT:NORMAL).setSmallIcon(R.drawable.ic_familychat_notification).setLargeIcon(notificationLogo()).setColor(0xff7626c9).setContentTitle(e.optString("sender_name","FamilyChat")).setContentText(urgent?"Solicitou uma resposta":"Nova mensagem").setContentIntent(open(e)).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE);
        if(urgent){b.addAction(quickAction(e,0));b.addAction(quickAction(e,2));}
        b.addAction(new Notification.Action.Builder(null,"Responder",open(e)).build());
        getSystemService(NotificationManager.class).notify(id,b.build());
        if(urgent)checkPending(e.optLong("id"));
    }
    int dp(int n){return (int)(getResources().getDisplayMetrics().density*n+.5f);}
    GradientDrawable shape(int color,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;}
    GradientDrawable shapeStroke(int color,int strokeColor,int radius){GradientDrawable d=shape(color,radius);d.setStroke(dp(1),strokeColor);return d;}
    TextView overlayText(String value,int size,int color,boolean bold){TextView t=new TextView(this);t.setText(value);t.setTextSize(size);t.setTextColor(color);if(bold)t.setTypeface(null,Typeface.BOLD);return t;}
    Button overlayButton(String label,boolean primary){
        Button b=new Button(this);b.setText(label);b.setAllCaps(false);b.setTextSize(14);b.setTypeface(null,Typeface.BOLD);
        b.setTextColor(Color.WHITE);b.setMinWidth(0);b.setMinimumWidth(0);b.setMinHeight(0);b.setMinimumHeight(0);b.setPadding(dp(10),dp(8),dp(10),dp(8));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x38ffffff),primary?shape(0xff2ea68f,20):shapeStroke(0xff1e2c3a,0xff243447,18),null));
        b.setStateListAnimator(null);b.setGravity(Gravity.CENTER);return b;
    }
    void showOverlay(JSONObject e){removeOverlay();try{
        wm=getSystemService(WindowManager.class);
        int width=Math.min(dp(400),getResources().getDisplayMetrics().widthPixels-dp(36));
        LinearLayout box=new LinearLayout(this);box.setOrientation(LinearLayout.VERTICAL);box.setPadding(dp(20),dp(20),dp(20),dp(18));box.setBackground(shapeStroke(0xff17212b,0xff243447,26));box.setElevation(dp(16));
        LinearLayout header=new LinearLayout(this);header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo=new ImageView(this);logo.setImageResource(R.drawable.familychat_brand);logo.setScaleType(ImageView.ScaleType.FIT_CENTER);logo.setBackground(shape(0xfff9f7f8,20));logo.setClipToOutline(true);logo.setContentDescription("FamilyChat");
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(dp(54),dp(54));lp.rightMargin=dp(12);header.addView(logo,lp);
        LinearLayout titles=new LinearLayout(this);titles.setOrientation(LinearLayout.VERTICAL);
        TextView label=overlayText("SOLICITAÇÃO DE RESPOSTA",11,0xff36c9a4,true);label.setLetterSpacing(.04f);titles.addView(label);
        TextView title=overlayText("Mensagem importante de "+e.optString("sender_name","FamilyChat"),18,0xfff1f5f8,true);title.setMaxLines(3);title.setEllipsize(TextUtils.TruncateAt.END);titles.addView(title);
        header.addView(titles,new LinearLayout.LayoutParams(0,-2,1));
        long mid=e.optLong("id");
        boolean canRepeat=repeatEnabled()&&shown(mid)+1<ReminderPolicy.MAX_SHOWS;
        Button close=overlayButton("×",false);close.setContentDescription(canRepeat?"Adiar lembrete por um minuto":"Dispensar alerta");close.setTextSize(22);header.addView(close,new LinearLayout.LayoutParams(dp(46),dp(46)));close.setOnClickListener(v->snoozeRequest(mid));box.addView(header);
        TextView body=overlayText(e.optString("body","Nova mensagem"),16,0xfff1f5f8,false);body.setMaxLines(4);body.setEllipsize(TextUtils.TruncateAt.END);body.setBackground(shapeStroke(0xff1e2c3a,0xff243447,16));body.setPadding(dp(14),dp(12),dp(14),dp(12));
        LinearLayout.LayoutParams bodyParams=new LinearLayout.LayoutParams(-1,-2);bodyParams.topMargin=dp(14);bodyParams.bottomMargin=dp(14);box.addView(body,bodyParams);
        Button respond=overlayButton("Responder",true);box.addView(respond,new LinearLayout.LayoutParams(-1,dp(50)));
        if(getResources().getDisplayMetrics().heightPixels>=dp(580)&&getResources().getConfiguration().fontScale<=1.3f){
            TextView quickTitle=overlayText("Respostas rápidas",12,0xff8b9eb0,true);quickTitle.setPadding(0,dp(12),0,dp(6));box.addView(quickTitle);
            long uid=Api.prefs(this).getLong("uid",0),dest=e.optLong("target")==0?0:e.optLong("sender");
            for(int j=0;j<QuickReplies.OPTIONS.length;j+=2){LinearLayout row=new LinearLayout(this);
                for(int k=j;k<j+2;k++){final int choice=k;Button quick=overlayButton(QuickReplies.OPTIONS[k],false);quick.setContentDescription("Enviar "+QuickReplies.OPTIONS[k]);LinearLayout.LayoutParams qp=new LinearLayout.LayoutParams(0,dp(48),1);qp.setMargins(dp(3),dp(3),dp(3),dp(3));row.addView(quick,qp);quick.setOnClickListener(v->sendQuick(uid,mid,dest,choice));}
                box.addView(row);
            }
        }
        if(canRepeat){TextView hint=overlayText("Fechar adia o lembrete por 1 min.",12,0xff8b9eb0,false);hint.setGravity(Gravity.CENTER);hint.setPadding(0,dp(8),0,0);box.addView(hint);}
        respond.setOnClickListener(v->{removeOverlay();try{open(e).send();}catch(Exception ignored){}});
        WindowManager.LayoutParams p=new WindowManager.LayoutParams(width,-2,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE|WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,PixelFormat.TRANSLUCENT);p.gravity=Gravity.CENTER;
        wm.addView(box,p);overlay=box;overlayMid=mid;overlayTarget=e.optLong("target")==0?0:e.optLong("sender");
        Api.prefs(this).edit().putInt(alertKey(mid)+"_count",shown(mid)+1).putLong(alertKey(mid)+"_next",0).apply();
        main.postDelayed(()->{if(overlay==box)snoozeRequest(mid);},ReminderPolicy.CARD_MS);
        }catch(Exception ignored){removeOverlay();}
    }
    void removeOverlay(){overlayMid=0;overlayTarget=-1;if(overlay!=null&&wm!=null){try{wm.removeView(overlay);}catch(Exception ignored){}overlay=null;}}
    @Override public void onDestroy(){running=false;if(active==this)active=null;generation++;reminders.shutdownNow();if(worker!=null)worker.interrupt();main.removeCallbacksAndMessages(null);removeOverlay();super.onDestroy();}
}
