package br.com.dataevo.familychat;
import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.MediaRecorder;
import android.media.MediaPlayer;
import android.content.res.ColorStateList;
import android.os.*;
import android.provider.MediaStore;
import android.provider.Settings;
import android.net.Uri;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.util.UUID;
import java.io.*;
import android.util.Base64;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.*;

public class MainActivity extends Activity {
    static final int GREEN=0xff17212b, BG=0xff0e1621, CHAT_BG=0xff0a111a, ACCENT=0xff36c9a4, INK=0xfff1f5f8, MUTED=0xff8b9eb0, SURFACE=0xff17212b, SURFACE_ALT=0xff1e2c3a, BUBBLE_IN=0xff182533, BUBBLE_OUT=0xff1b5e52, BORDER=0xff243447, ACTION=0xff2ea68f;
    static volatile boolean visible=false;
    final ExecutorService io=Executors.newSingleThreadExecutor();
    final Handler main=new Handler(Looper.getMainLooper());
    LinearLayout root, messages, top; ScrollView scroll; EditText input; CheckBox important;
    long historyAnchor=0;
    boolean jumpToAnchor=false;
    Button recentMessages;
    LinearLayout searchBar;
    EditText searchInput;
    TextView searchCount;
    Button searchOlder,searchNewer;
    final java.util.ArrayList<Long> searchHits=new java.util.ArrayList<>();
    int searchIndex=-1,searchGeneration=0;
    String searchTerm="";
    Runnable searchPending;
    long target=0, reply=0, loadedTarget=-1; String targetName="Família", lastJson="", replyAuthor="", replyPreviewText="";
    boolean replyFromGroup=false;
    JSONObject currentPinned=null;
    LinearLayout pinnedBanner; TextView pinnedBannerAuthor,pinnedBannerPreview;
    boolean logged=false, busy=false, fetching=false; TextView status,replyBarAuthor,replyBarPreview; LinearLayout replyBar;
    boolean listing=false,listFetching=false;
    LinearLayout conversationRows;
    String listJson="";
    Button familyButton;
    Button sendButton,micButton,attachButton;
    MediaRecorder recorder; MediaPlayer player; File recording,playing;
    AlertDialog recordingDialog,voicePreview;
    long playbackGeneration=0;
    long playingMid=0,loadingAudioMid=0;
    boolean playerPrepared=false,playerPaused=false,userSeekingAudio=false,deferredAudioRender=false;
    int playerDurationMs=0,audioSpeedIndex=0;
    static final class AudioRowViews { Button play,speed; SeekBar seek; TextView time; }
    final java.util.HashMap<Long,AudioRowViews> audioRowViews=new java.util.HashMap<>();
    final java.util.HashMap<Long,Integer> audioDurationsMs=new java.util.HashMap<>();
    final Runnable audioProgressTick=new Runnable(){
        public void run(){
            if(player!=null&&playerPrepared&&!playerPaused&&playingMid>0){
                syncAudioRow(playingMid);
                main.postDelayed(this,250);
            }
        }
    };
    long mediaTarget,mediaReply;
    boolean mediaImportant;
    String mediaSession="",mediaDraft="";
    boolean pendingRecord=false;
    boolean choosingImage=false,savingImage=false;
    byte[] pendingSaveBytes=null;
    boolean hasMoreOlder=false,loadingOlder=false,preservePrependScroll=false;
    int prependOldHeight=0,prependOldY=0;
    final java.util.HashMap<Long,View> rowViewsByMid=new java.util.HashMap<>();
    final java.util.HashMap<Long,View> bubbleViewsByMid=new java.util.HashMap<>();
    long flashHighlightMid=0;
    Runnable clearFlashHighlight;
    final java.util.Set<Dialog> activeDialogs=java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    void applyScreenSecurity(){
        if(getWindow()==null)return;
        if(Api.screenSecure(this))getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    void showTracked(Dialog dialog){
        activeDialogs.add(dialog);
        if(dialog.getWindow()!=null){
            if(Api.screenSecure(this))dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            if(dialog instanceof AlertDialog)dialog.getWindow().setBackgroundDrawable(roundedStroke(SURFACE,BORDER,24));
        }
        dialog.show();
    }
    void dismissDialogs(){for(Dialog dialog:new java.util.ArrayList<>(activeDialogs))if(dialog.isShowing())dialog.dismiss();activeDialogs.clear();}
    final ExecutorService mediaIo=Executors.newSingleThreadExecutor();
    final ExecutorService queueIo=Executors.newSingleThreadExecutor();
    final ExecutorService typingIo=Executors.newSingleThreadExecutor();
    final android.util.LruCache<String,Bitmap> imageCache=new android.util.LruCache<String,Bitmap>(8*1024*1024){
        @Override protected int sizeOf(String key,Bitmap value){return value.getAllocationByteCount();}
    };
    final android.util.LruCache<String,Bitmap> avatarCache=new android.util.LruCache<String,Bitmap>(4*1024*1024){
        @Override protected int sizeOf(String key,Bitmap value){return value.getAllocationByteCount();}
    };
    final java.util.HashSet<String> loadingImages=new java.util.HashSet<>();
    final java.util.HashSet<String> loadingAvatars=new java.util.HashSet<>();
    final java.util.HashMap<Long,Long> avatarVersions=new java.util.HashMap<>();
    String myName="";
    boolean serverEncryptedAtRest=false;
    long myAvatarUpdated=0;
    File pendingCameraFile=null;
    boolean pendingCameraForAvatar=false;
    TextView chatSubtitle;
    FrameLayout chatAvatarSlot;
    long chatAvatarVersion=-1;
    Button scrollBottomBtn;
    int unseenTailCount=0;
    long lastSeenTailId=0;
    boolean forceScrollToBottom=false;
    long lastTypingSentAt=0;
    String lastTypingState="idle";
    long lastTypingTarget=-1;
    Runnable typingIdleTask;
    Runnable recordingTypingTask;
    FrameLayout settingsAvatarSlot;
    Button settingsRemoveAvatarBtn;
    final Runnable refresh=new Runnable(){public void run(){if(logged&&visible){if(Api.token(MainActivity.this).isEmpty())endLocalSession();else{Outbox.kick(MainActivity.this);refreshScreen();}}main.postDelayed(this,4000);}};
    int dp(float n){return (int)(n*getResources().getDisplayMetrics().density+.5f);}
    int constrainedWidth(int maxDp){int w=getResources().getDisplayMetrics().widthPixels,m=dp(maxDp);return w>m?m:LinearLayout.LayoutParams.MATCH_PARENT;}
    int bubbleMaxWidth(){int w=getResources().getDisplayMetrics().widthPixels;return Math.min(dp(304),(int)(w*0.80f));}
    TextView text(String s,int size){TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(INK);return t;}
    GradientDrawable rounded(int color,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;}
    GradientDrawable roundedCorners(int color,int tl,int tr,int br,int bl){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadii(new float[]{dp(tl),dp(tl),dp(tr),dp(tr),dp(br),dp(br),dp(bl),dp(bl)});return d;}
    GradientDrawable roundedStroke(int color,int strokeColor,int radius){GradientDrawable d=rounded(color,radius);d.setStroke(dp(1),strokeColor);return d;}
    RippleDrawable rippleRounded(int bgColor,int radius){return new RippleDrawable(ColorStateList.valueOf(0x33ffffff),rounded(bgColor,radius),rounded(Color.WHITE,radius));}
    RippleDrawable rippleStroke(int bgColor,int strokeColor,int radius){return new RippleDrawable(ColorStateList.valueOf(0x33ffffff),roundedStroke(bgColor,strokeColor,radius),rounded(Color.WHITE,radius));}
    Button button(String s){Button b=new Button(this);b.setText(s);b.setAllCaps(false);b.setTextSize(15);b.setTypeface(null,Typeface.BOLD);b.setTextColor(INK);b.setMinHeight(dp(48));b.setMinimumHeight(dp(48));b.setPadding(dp(18),dp(11),dp(18),dp(11));b.setBackground(rippleStroke(SURFACE_ALT,BORDER,18));b.setStateListAnimator(null);b.setGravity(Gravity.CENTER);return b;}
    Button primaryButton(String s){Button b=new Button(this);b.setText(s);b.setAllCaps(false);b.setTextSize(15.5f);b.setTypeface(null,Typeface.BOLD);b.setTextColor(Color.WHITE);b.setMinHeight(dp(52));b.setMinimumHeight(dp(52));b.setPadding(dp(22),dp(12),dp(22),dp(12));b.setBackground(rippleRounded(ACTION,24));b.setStateListAnimator(null);b.setGravity(Gravity.CENTER);return b;}
    Button ghostButton(String s){Button b=new Button(this);b.setText(s);b.setAllCaps(false);b.setTextSize(14.5f);b.setTypeface(null,Typeface.BOLD);b.setTextColor(ACCENT);b.setMinHeight(dp(46));b.setMinimumHeight(dp(46));b.setPadding(dp(16),dp(10),dp(16),dp(10));b.setBackground(rippleRounded(Color.TRANSPARENT,18));b.setStateListAnimator(null);b.setGravity(Gravity.CENTER);return b;}
    EditText field(String hint,int type){EditText e=new EditText(this);e.setHint(hint);e.setHintTextColor(MUTED);e.setTextColor(INK);e.setTextSize(15.5f);e.setInputType(type);e.setSingleLine(true);e.setMinHeight(dp(52));e.setPadding(dp(16),dp(14),dp(16),dp(14));e.setBackground(roundedStroke(SURFACE_ALT,BORDER,18));return e;}
    LinearLayout vertical(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);return l;}
    LinearLayout card(int padH,int padV){LinearLayout c=vertical();c.setBackground(roundedStroke(SURFACE,BORDER,20));c.setPadding(dp(padH),dp(padV),dp(padH),dp(padV));return c;}
    Switch styledSwitch(String label,boolean checked){Switch sw=new Switch(this);sw.setText(label);sw.setTextColor(INK);sw.setTextSize(15);sw.setMinHeight(dp(50));sw.setChecked(checked);int[][] states=new int[][]{new int[]{android.R.attr.state_checked},new int[]{}};sw.setThumbTintList(new ColorStateList(states,new int[]{ACCENT,0xffb0c0d0}));sw.setTrackTintList(new ColorStateList(states,new int[]{0x8836c9a4,BORDER}));return sw;}
    void page(){
        root=vertical();root.setBackgroundColor(BG);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        if(Build.VERSION.SDK_INT>=30){
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v,insets)->{
                android.graphics.Insets bars=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                android.graphics.Insets ime=insets.getInsets(WindowInsets.Type.ime());
                v.setPadding(bars.left,bars.top,bars.right,Math.max(bars.bottom,ime.bottom));
                if(scroll!=null&&messages!=null&&logged&&historyAnchor==0&&ime.bottom>bars.bottom){ScrollView current=scroll;LinearLayout rows=messages;current.post(()->{if(scroll==current&&messages==rows&&historyAnchor==0)current.scrollTo(0,Math.max(0,rows.getHeight()-current.getHeight()));});}
                return insets;
            });
        }else root.setPadding(0,0,0,0);
        getWindow().setStatusBarColor(GREEN);getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(0);
        setContentView(root);root.requestApplyInsets();
    }
    Button iconButton(String icon,String label,int color){Button b=new Button(this);b.setText(icon);b.setAllCaps(false);b.setContentDescription(label);b.setTextSize(20);b.setTextColor(Color.WHITE);b.setMinWidth(0);b.setMinimumWidth(0);b.setMinHeight(0);b.setMinimumHeight(0);b.setPadding(0,0,0,0);b.setBackground(rippleRounded(color,999));b.setStateListAnimator(null);b.setGravity(Gravity.CENTER);return b;}
    void heading(String title){TextView t=text(title,26);t.setTypeface(null,Typeface.BOLD);t.setTextColor(ACCENT);root.addView(t);}
    ImageView brandLogo(){ImageView logo=new ImageView(this);logo.setImageResource(R.drawable.familychat_brand);logo.setScaleType(ImageView.ScaleType.FIT_CENTER);logo.setContentDescription("Logomarca FamilyChat");logo.setBackground(rounded(0xfff9f7f8,22));logo.setClipToOutline(true);return logo;}
    View contactAvatar(long id,String name,int size){return contactAvatar(id,name,size,avatarVersions.containsKey(id)?avatarVersions.get(id):0L);}
    View contactAvatar(long id,String name,int size,long avatarUpdated){
        if(id==0)return brandLogo();
        FrameLayout frame=new FrameLayout(this);
        frame.setBackground(rounded(ChatPresentation.avatarColor(id),999));
        frame.setClipToOutline(true);
        frame.setContentDescription("Avatar de "+name);
        TextView a=text(ChatPresentation.initials(name),size);
        a.setGravity(Gravity.CENTER);
        a.setTextColor(INK);
        frame.addView(a,new FrameLayout.LayoutParams(-1,-1));
        if(avatarUpdated>0){
            long myUid=Api.prefs(this).getLong("uid",0);
            String key=myUid+":"+id+":"+avatarUpdated;
            ImageView img=new ImageView(this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setContentDescription("Avatar de "+name);
            Bitmap cached=avatarCache.get(key);
            if(cached!=null){
                img.setImageBitmap(cached);
                frame.addView(img,new FrameLayout.LayoutParams(-1,-1));
            }else{
                img.setVisibility(View.GONE);
                frame.addView(img,new FrameLayout.LayoutParams(-1,-1));
                String session=Api.token(this);
                if(!session.isEmpty()&&loadingAvatars.add(key)){
                    mediaIo.execute(()->{
                        Bitmap bmp=null;
                        try{
                            byte[] raw=Api.callBytes(this,"/v1/avatar/"+id+"?v="+avatarUpdated,session);
                            bmp=BitmapFactory.decodeByteArray(raw,0,raw.length);
                        }catch(Exception ignored){}
                        final Bitmap decoded=bmp;
                        runOnUiThread(()->{
                            loadingAvatars.remove(key);
                            if(!logged||!session.equals(Api.token(this))){if(decoded!=null)decoded.recycle();return;}
                            if(decoded!=null){
                                avatarCache.put(key,decoded);
                                img.setImageBitmap(decoded);
                                img.setVisibility(View.VISIBLE);
                            }
                        });
                    });
                }
            }
        }
        return frame;
    }
    void refreshChatAvatar(long avatarUpdated){
        if(chatAvatarSlot==null)return;
        chatAvatarVersion=avatarUpdated;
        chatAvatarSlot.removeAllViews();
        chatAvatarSlot.addView(contactAvatar(target,targetName,20,avatarUpdated),new FrameLayout.LayoutParams(-1,-1));
    }
    void refreshSettingsAvatar(){
        if(settingsAvatarSlot!=null){
            long uid=Api.prefs(this).getLong("uid",0);
            settingsAvatarSlot.removeAllViews();
            settingsAvatarSlot.addView(contactAvatar(uid,myName.isEmpty()?"Você":myName,26,myAvatarUpdated),new FrameLayout.LayoutParams(-1,-1));
        }
        if(settingsRemoveAvatarBtn!=null)settingsRemoveAvatarBtn.setVisibility(myAvatarUpdated>0?View.VISIBLE:View.GONE);
    }
    void cancelTypingTasks(){
        if(typingIdleTask!=null){main.removeCallbacks(typingIdleTask);typingIdleTask=null;}
        if(recordingTypingTask!=null){main.removeCallbacks(recordingTypingTask);recordingTypingTask=null;}
    }
    void sendTypingState(long dest,String state,boolean force){
        if(!logged||dest<0)return;
        if("idle".equals(state)&&!force&&"idle".equals(lastTypingState))return;
        long nowMs=SystemClock.elapsedRealtime();
        if(!"idle".equals(state)&&!force&&state.equals(lastTypingState)&&dest==lastTypingTarget&&(nowMs-lastTypingSentAt)<ChatPresentation.TYPING_THROTTLE_MS)return;
        lastTypingState=state;
        lastTypingTarget=dest;
        lastTypingSentAt=nowMs;
        String session=Api.token(this);
        if(session.isEmpty())return;
        typingIo.execute(()->{try{if(session.equals(Api.token(this)))Api.callSession(this,"/v1/typing",Api.obj("target",dest,"state",state),session);}catch(Exception ignored){}});
    }
    void stopTypingSilently(){
        cancelTypingTasks();
        if(!"idle".equals(lastTypingState)&&lastTypingTarget>=0){
            sendTypingState(lastTypingTarget,"idle",true);
        }
    }
    void updateChatSubtitle(JSONArray typingArr){
        if(chatSubtitle==null)return;
        if(typingArr==null||typingArr.length()==0){
            chatSubtitle.setText("FamilyChat");
            chatSubtitle.setTextColor(0xffd1ebe4);
            return;
        }
        java.util.ArrayList<String> typ=new java.util.ArrayList<>();
        java.util.ArrayList<String> rec=new java.util.ArrayList<>();
        for(int i=0;i<typingArr.length();i++){
            JSONObject item=typingArr.optJSONObject(i);
            if(item==null)continue;
            String st=item.optString("state","");
            String nm=item.optString("name","");
            if("recording".equals(st))rec.add(nm);
            else if("typing".equals(st))typ.add(nm);
        }
        String label=ChatPresentation.formatTypingSubtitle(typ.toArray(new String[0]),rec.toArray(new String[0]));
        if(label.isEmpty()){
            chatSubtitle.setText("FamilyChat");
            chatSubtitle.setTextColor(0xffd1ebe4);
        }else{
            chatSubtitle.setText(label);
            chatSubtitle.setTextColor(ACCENT);
        }
    }
    int distanceFromBottomPx(){
        if(scroll==null||messages==null)return 0;
        return Math.max(0,messages.getHeight()-scroll.getHeight()-scroll.getScrollY());
    }
    boolean isNearBottom(){
        return distanceFromBottomPx()<=dp(ChatPresentation.SCROLL_BOTTOM_THRESHOLD_DP);
    }
    void updateScrollBottomButton(){
        if(scrollBottomBtn==null)return;
        int dist=distanceFromBottomPx();
        if(historyAnchor==0&&dist<=dp(ChatPresentation.SCROLL_BOTTOM_THRESHOLD_DP))unseenTailCount=0;
        boolean show=ChatPresentation.shouldShowScrollToBottom(dist,dp(ChatPresentation.SCROLL_BOTTOM_THRESHOLD_DP),historyAnchor!=0,unseenTailCount);
        scrollBottomBtn.setText(ChatPresentation.formatScrollToBottomLabel(unseenTailCount));
        scrollBottomBtn.setVisibility(show?View.VISIBLE:View.GONE);
    }
    void error(Exception e){Toast.makeText(this,e.getMessage()==null?"Falha de conexão":e.getMessage(),Toast.LENGTH_LONG).show();}
    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        applyScreenSecurity();
        if(b==null){
            CaptureProvider.clearCache(this);
        }else{
            String camPath=b.getString("pendingCameraPath","");
            if(!camPath.isEmpty())pendingCameraFile=new File(camPath);
            pendingCameraForAvatar=b.getBoolean("pendingCameraForAvatar",false);
            mediaTarget=b.getLong("mediaTarget",0);
            mediaReply=b.getLong("mediaReply",0);
            mediaImportant=b.getBoolean("mediaImportant",false);
            mediaDraft=b.getString("mediaDraft","");
            mediaSession=Api.token(this);
        }
        if(Build.VERSION.SDK_INT>=33)getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,this::navigateBack);
        if(Api.token(this).isEmpty())auth(false);
        else{people();applyIntent();if(Api.prefs(this).getBoolean("background",false))startConnection();}
        main.post(refresh);
    }
    @Override protected void onSaveInstanceState(Bundle out){
        super.onSaveInstanceState(out);
        if(pendingCameraFile!=null)out.putString("pendingCameraPath",pendingCameraFile.getAbsolutePath());
        out.putBoolean("pendingCameraForAvatar",pendingCameraForAvatar);
        out.putLong("mediaTarget",mediaTarget);
        out.putLong("mediaReply",mediaReply);
        out.putBoolean("mediaImportant",mediaImportant);
        out.putString("mediaDraft",mediaDraft==null?"":mediaDraft);
    }
    @Override protected void onResume(){super.onResume();visible=true;MessageService.foreground();if(logged){if(Api.token(this).isEmpty())endLocalSession();else{Outbox.kick(this);applyIntent();refreshScreen();if(pendingRecord){pendingRecord=false;beginRecording();}}}}
    @Override protected void onPause(){visible=false;stopTypingSilently();if(recorder!=null)finishRecording(false);if(voicePreview!=null)voicePreview.dismiss();stopAudio();super.onPause();}
    @Override protected void onStop(){super.onStop();if(logged&&!isChangingConfigurations()&&!choosingImage&&!savingImage)MessageService.background();}
    @Override protected void onDestroy(){main.removeCallbacks(refresh);cancelTypingTasks();if(recorder!=null)finishRecording(false);if(voicePreview!=null)voicePreview.dismiss();stopAudio();io.shutdownNow();mediaIo.shutdownNow();queueIo.shutdown();typingIo.shutdownNow();imageCache.evictAll();avatarCache.evictAll();loadingAvatars.clear();if(!isChangingConfigurations())CaptureProvider.clearCache(this);super.onDestroy();}
    @Override protected void onNewIntent(Intent i){super.onNewIntent(i);setIntent(i);if(logged){applyIntent();refreshScreen();}}
    void navigateBack(){if(busy)return;if(logged&&!listing&&searchBar!=null&&searchBar.getVisibility()==View.VISIBLE)closeSearch();else if(logged&&!listing)people();else if(isTaskRoot())moveTaskToBack(false);else finish();}
    // Android 13+ uses the platform callback registered above; this supports Android 8–12.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed(){navigateBack();}
    void refreshScreen(){if(listing)loadConversations();else load();}
    void applyIntent(){Intent i=getIntent();if(i!=null&&i.hasExtra("target")){
        long dest=i.getLongExtra("target",-1),owner=i.getLongExtra("uid",-1),parent=i.getLongExtra("reply",0);
        String name=i.getStringExtra("name");i.removeExtra("target");i.removeExtra("reply");i.removeExtra("name");i.removeExtra("uid");
        if(!logged||busy||owner<=0||owner!=Api.prefs(this).getLong("uid",0)||dest<0||dest==owner)return;
        boolean changed=listing||target!=dest;target=dest;targetName=name==null?(target==0?"Família":"Conversa"):name;
        if(parent>0)setReplyTarget(parent,"Respondendo à mensagem","");else clearReplyTarget();
        if(changed)chat();else updateTitle();
    }}
    void setReplyTarget(long mid,String author,String preview){
        setReplyTarget(mid,author,preview,false);
    }
    void setReplyTarget(long mid,String author,String preview,boolean fromGroup){
        if(mid<=0){clearReplyTarget();return;}
        reply=mid;
        replyFromGroup=fromGroup;
        replyAuthor=(author==null||author.trim().isEmpty())?"Mensagem":author.trim();
        replyPreviewText=preview==null?"":preview;
        updateReplyBar();
    }
    void setReplyFromMessage(JSONObject m,long uid){
        setReplyFromMessage(m,uid,false);
    }
    void setReplyFromMessage(JSONObject m,long uid,boolean fromGroup){
        if(m==null||m.optBoolean("deleted",false))return;
        long mid=m.optLong("id",0);
        if(mid<=0)return;
        boolean own=m.optLong("sender")==uid;
        setReplyTarget(mid,ChatPresentation.quoteAuthorLabel(own,m.optString("sender_name",""),fromGroup),ChatPresentation.replySnippet(m.optString("media_kind",""),m.optString("body","")),fromGroup);
    }
    void clearReplyTarget(){
        reply=0;replyFromGroup=false;replyAuthor="";replyPreviewText="";updateReplyBar();
    }
    void updateReplyBar(){
        if(replyBar==null)return;
        if(reply>0){
            replyBarAuthor.setText(replyAuthor.isEmpty()?"Respondendo à mensagem":replyAuthor);
            replyBarPreview.setText(replyPreviewText.isEmpty()?"Toque para ver a mensagem":replyPreviewText);
            replyBar.setVisibility(View.VISIBLE);
        }else{
            replyBar.setVisibility(View.GONE);
        }
    }
    void syncReplyWithHistory(JSONArray rows,long uid){
        if(reply<=0||replyFromGroup||rows==null)return;
        for(int i=0;i<rows.length();i++){
            JSONObject m=rows.optJSONObject(i);
            if(m!=null&&m.optLong("id")==reply){
                if(m.optBoolean("deleted",false)){
                    clearReplyTarget();
                    Toast.makeText(this,"A mensagem citada foi apagada",Toast.LENGTH_SHORT).show();
                }else{
                    setReplyFromMessage(m,uid,false);
                }
                return;
            }
        }
    }
    void updatePinnedBanner(){
        if(pinnedBanner==null)return;
        if(currentPinned!=null&&currentPinned.optLong("id",0)>0){
            long uid=Api.prefs(this).getLong("uid",0);
            boolean own=currentPinned.optLong("sender",0)==uid;
            pinnedBannerAuthor.setText(ChatPresentation.pinnedBannerTitle(own,currentPinned.optString("sender_name","")));
            pinnedBannerPreview.setText(currentPinned.optString("preview",currentPinned.optString("body","")));
            pinnedBanner.setVisibility(View.VISIBLE);
        }else{
            pinnedBanner.setVisibility(View.GONE);
        }
    }
    void openGroupAnchor(long mid){
        if(mid<=0||!logged)return;
        target=0;targetName="Família";clearReplyTarget();chat();openSearchResult(mid);
    }
    void clearChatTransientState(){
        if(clearFlashHighlight!=null){main.removeCallbacks(clearFlashHighlight);clearFlashHighlight=null;}
        cancelTypingTasks();
        flashHighlightMid=0;
        hasMoreOlder=false;loadingOlder=false;preservePrependScroll=false;
        prependOldHeight=0;prependOldY=0;
        unseenTailCount=0;lastSeenTailId=0;forceScrollToBottom=false;
        chatAvatarVersion=-1;
        rowViewsByMid.clear();
        bubbleViewsByMid.clear();
        audioRowViews.clear();
        audioDurationsMs.clear();
    }
    void endLocalSession(){
        stopTypingSilently();
        pendingRecord=false;choosingImage=false;savingImage=false;pendingSaveBytes=null;
        if(pendingCameraFile!=null){pendingCameraFile.delete();pendingCameraFile=null;}
        pendingCameraForAvatar=false;
        CaptureProvider.clearCache(this);
        myName="";myAvatarUpdated=0;serverEncryptedAtRest=false;avatarCache.evictAll();loadingAvatars.clear();avatarVersions.clear();
        settingsAvatarSlot=null;settingsRemoveAvatarBtn=null;
        chatSubtitle=null;chatAvatarSlot=null;scrollBottomBtn=null;
        currentPinned=null;pinnedBanner=null;pinnedBannerAuthor=null;pinnedBannerPreview=null;
        clearReplyTarget();
        clearChatTransientState();
        dismissDialogs();
        stopService(new Intent(this,MessageService.class));
        if(recorder!=null)finishRecording(false);if(voicePreview!=null)voicePreview.dismiss();
        Api.clear(this);auth(false);
    }
    void auth(boolean register){
        logged=false;listing=false;busy=false;messages=null;scroll=null;input=null;important=null;replyBar=null;replyBarAuthor=null;replyBarPreview=null;currentPinned=null;pinnedBanner=null;pinnedBannerAuthor=null;pinnedBannerPreview=null;chatSubtitle=null;chatAvatarSlot=null;scrollBottomBtn=null;settingsAvatarSlot=null;settingsRemoveAvatarBtn=null;attachButton=null;micButton=null;sendButton=null;clearReplyTarget();historySnapshot=new JSONArray();listJson="";imageCache.evictAll();loadingImages.clear();avatarCache.evictAll();loadingAvatars.clear();avatarVersions.clear();myName="";myAvatarUpdated=0;serverEncryptedAtRest=false;pendingSaveBytes=null;savingImage=false;choosingImage=false;clearChatTransientState();stopAudio();page();root.setBackgroundColor(BG);
        ScrollView loginScroll=new ScrollView(this);loginScroll.setFillViewport(true);
        LinearLayout authWrap=vertical();authWrap.setGravity(Gravity.CENTER);authWrap.setPadding(dp(18),dp(24),dp(18),dp(24));
        LinearLayout form=vertical();form.setBackground(roundedStroke(SURFACE,BORDER,26));form.setPadding(dp(24),dp(28),dp(24),dp(24));form.setElevation(dp(8));
        LinearLayout.LayoutParams formLp=new LinearLayout.LayoutParams(constrainedWidth(440),-2);formLp.gravity=Gravity.CENTER_HORIZONTAL;
        authWrap.addView(form,formLp);loginScroll.addView(authWrap);root.addView(loginScroll,new LinearLayout.LayoutParams(-1,0,1));
        ImageView logo=brandLogo();LinearLayout.LayoutParams logoParams=new LinearLayout.LayoutParams(dp(108),dp(108));logoParams.gravity=Gravity.CENTER_HORIZONTAL;logoParams.bottomMargin=dp(16);form.addView(logo,logoParams);
        TextView brand=text("FamilyChat",26);brand.setGravity(Gravity.CENTER);brand.setTypeface(null,Typeface.BOLD);brand.setTextColor(INK);form.addView(brand);
        TextView tagline=text(register?"Crie sua conta com o convite da família":"Conversas privadas da sua família",14);tagline.setGravity(Gravity.CENTER);tagline.setTextColor(MUTED);tagline.setPadding(0,dp(4),0,dp(22));form.addView(tagline);
        EditText mail=field("E-mail",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        EditText password=field("Senha",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText name=field("Seu nome",InputType.TYPE_CLASS_TEXT);EditText invite=field("Código de convite",InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams fGap=new LinearLayout.LayoutParams(-1,-2);fGap.bottomMargin=dp(12);
        form.addView(mail,fGap);
        LinearLayout.LayoutParams fGap2=new LinearLayout.LayoutParams(-1,-2);fGap2.bottomMargin=dp(12);
        form.addView(password,fGap2);
        if(register){
            LinearLayout.LayoutParams fGap3=new LinearLayout.LayoutParams(-1,-2);fGap3.bottomMargin=dp(12);
            form.addView(name,fGap3);
            LinearLayout.LayoutParams fGap4=new LinearLayout.LayoutParams(-1,-2);fGap4.bottomMargin=dp(12);
            form.addView(invite,fGap4);
        }
        Button enter=primaryButton(register?"Criar conta":"Entrar");
        LinearLayout.LayoutParams enterLp=new LinearLayout.LayoutParams(-1,-2);enterLp.topMargin=dp(8);enterLp.bottomMargin=dp(10);
        form.addView(enter,enterLp);
        Button switcher=button(register?"Já tenho conta":"Tenho um convite");
        LinearLayout.LayoutParams swLp=new LinearLayout.LayoutParams(-1,-2);swLp.bottomMargin=dp(6);
        form.addView(switcher,swLp);
        switcher.setOnClickListener(v->auth(!register));
        if(!register){
            Button recovery=ghostButton("Esqueci minha senha");
            LinearLayout.LayoutParams recLp=new LinearLayout.LayoutParams(-1,-2);recLp.topMargin=dp(2);
            form.addView(recovery,recLp);
            recovery.setOnClickListener(v->recoverAccount(mail.getText().toString()));
        }
        TextView notice=text("Acesso por convite · Criptografia ponta a ponta e HTTPS",12);notice.setGravity(Gravity.CENTER);notice.setTextColor(MUTED);notice.setPadding(0,dp(14),0,0);form.addView(notice);
        enter.setOnClickListener(v->{enter.setEnabled(false);switcher.setEnabled(false);String m=mail.getText().toString(),p=password.getText().toString(),n=name.getText().toString(),i=invite.getText().toString();
            io.execute(()->{try{JSONObject r=Api.call(this,register?"/v1/register":"/v1/login",Api.obj("email",m,"password",p,"name",n,"invite",i,"device",ChatPresentation.formatDeviceLabel(Build.MANUFACTURER,Build.MODEL)),false);
                Api.save(this,r.getString("token"),r.getLong("uid"));runOnUiThread(()->{people();permissions();});
            }catch(Exception e){runOnUiThread(()->{enter.setEnabled(true);switcher.setEnabled(true);error(e);});}});
        });
    }
    EditText passwordField(String label){return field(label,InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);}
    void recoverAccount(String initialEmail){
        LinearLayout panel=vertical();panel.setPadding(dp(20),dp(14),dp(20),dp(10));
        TextView hint=text("Peça um código de recuperação ao administrador da família. O código vale por uma hora.",13);hint.setTextColor(MUTED);hint.setPadding(0,0,0,dp(14));panel.addView(hint);
        EditText email=field("E-mail",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);email.setText(initialEmail);
        EditText code=field("Código de recuperação",InputType.TYPE_CLASS_TEXT);EditText password=passwordField("Nova senha (6+ caracteres)");
        LinearLayout.LayoutParams g1=new LinearLayout.LayoutParams(-1,-2);g1.bottomMargin=dp(10);panel.addView(email,g1);
        LinearLayout.LayoutParams g2=new LinearLayout.LayoutParams(-1,-2);g2.bottomMargin=dp(10);panel.addView(code,g2);
        panel.addView(password,new LinearLayout.LayoutParams(-1,-2));
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Recuperar conta").setView(panel).setNegativeButton("Cancelar",null).setPositiveButton("Redefinir",null).create();
        dialog.setOnShowListener(d->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String m=email.getText().toString(),c=code.getText().toString(),p=password.getText().toString();
            if(p.length()<6||p.length()>128){password.setError("Use de 6 a 128 caracteres");return;}
            v.setEnabled(false);io.execute(()->{try{
                Api.call(this,"/v1/recover",Api.obj("email",m,"code",c,"password",p),false);
                runOnUiThread(()->{dialog.dismiss();Toast.makeText(this,"Senha redefinida. Entre novamente.",Toast.LENGTH_LONG).show();});
            }catch(Exception e){runOnUiThread(()->{v.setEnabled(true);error(e);});}});
        }));showTracked(dialog);
    }
    void changePassword(){
        LinearLayout panel=vertical();panel.setPadding(dp(20),dp(14),dp(20),dp(10));
        EditText current=passwordField("Senha atual"),next=passwordField("Nova senha (6+ caracteres)");
        LinearLayout.LayoutParams g1=new LinearLayout.LayoutParams(-1,-2);g1.bottomMargin=dp(10);panel.addView(current,g1);
        panel.addView(next,new LinearLayout.LayoutParams(-1,-2));
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Alterar senha").setView(panel).setNegativeButton("Cancelar",null).setPositiveButton("Salvar",null).create();
        String session=Api.token(this);
        dialog.setOnShowListener(d->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String old=current.getText().toString(),password=next.getText().toString();
            if(password.length()<6||password.length()>128){next.setError("Use de 6 a 128 caracteres");return;}
            v.setEnabled(false);io.execute(()->{try{
                Api.callSession(this,"/v1/password",Api.obj("current",old,"password",password),session);
                runOnUiThread(()->{dialog.dismiss();Toast.makeText(this,"Senha alterada e demais sessões encerradas.",Toast.LENGTH_LONG).show();});
            }catch(Exception e){runOnUiThread(()->{v.setEnabled(true);error(e);});}});
        }));showTracked(dialog);
    }
    void revokeOtherSessions(Runnable onDone){
        String session=Api.token(this);new AlertDialog.Builder(this).setTitle("Encerrar outras sessões?").setMessage("Os outros aparelhos precisarão entrar novamente. Este aparelho continuará conectado.").setNegativeButton("Cancelar",null).setPositiveButton("Encerrar",(d,w)->io.execute(()->{try{
            Api.callSession(this,"/v1/sessions/revoke-others",Api.obj(),session);
            runOnUiThread(()->{Toast.makeText(this,"Outras sessões encerradas.",Toast.LENGTH_LONG).show();if(onDone!=null)onDone.run();});
        }catch(Exception e){runOnUiThread(()->error(e));}})).show();
    }
    void issueRecovery(long member,String name){
        if(!logged||!Api.isAdmin(this))return;
        String session=Api.token(this);new AlertDialog.Builder(this).setTitle("Gerar código para "+name+"?").setMessage("Entregue o código pessoalmente ou por um canal privado. Ele poderá redefinir a senha e expira em uma hora.").setNegativeButton("Cancelar",null).setPositiveButton("Gerar",(d,w)->io.execute(()->{try{
            JSONObject r=Api.callSession(this,"/v1/admin/recovery",Api.obj("id",member),session);
            runOnUiThread(()->{if(!logged||!session.equals(Api.token(this)))return;
                TextView code=text(r.optString("code"),18);code.setTextIsSelectable(true);code.setPadding(dp(24),dp(16),dp(24),dp(16));
                AlertDialog result=new AlertDialog.Builder(this).setTitle("Código de recuperação • 1 hora").setView(code).setPositiveButton("Fechar",null).create();
                result.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);showTracked(result);
            });
        }catch(Exception e){runOnUiThread(()->error(e));}})).show();
    }
    void permissions(){
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},1);
        new AlertDialog.Builder(this).setTitle("Receber mensagens em segundo plano").setMessage("Ative a conexão de mensagens e, se desejar, permita alertas centrais sobre outros aplicativos. É possível desativar ambos a qualquer momento.").setPositiveButton("Ativar conexão",(d,w)->{Api.prefs(this).edit().putBoolean("background",true).apply();startConnection();}).setNegativeButton("Agora não",null).show();
    }
    void startConnection(){try{startForegroundService(new Intent(this,MessageService.class));}catch(Exception e){error(e);}}
    String alwaysKey(){return "always_reply_"+Api.prefs(this).getLong("uid",0);}
    boolean alwaysReply(){return Api.prefs(this).getBoolean(alwaysKey(),false);}
    void settings(){
        if(!logged||!listing)return;
        LinearLayout panel=vertical();panel.setPadding(dp(18),dp(14),dp(18),dp(16));
        LinearLayout profileCard=card(18,18);profileCard.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams pclp=new LinearLayout.LayoutParams(-1,-2);pclp.bottomMargin=dp(14);
        TextView profileHeading=text("Foto de perfil",14);profileHeading.setTypeface(null,Typeface.BOLD);profileHeading.setTextColor(ACCENT);profileCard.addView(profileHeading);
        settingsAvatarSlot=new FrameLayout(this);
        LinearLayout.LayoutParams salp=new LinearLayout.LayoutParams(dp(80),dp(80));salp.topMargin=dp(12);salp.bottomMargin=dp(10);
        profileCard.addView(settingsAvatarSlot,salp);
        if(!myName.isEmpty()){TextView profileName=text(myName,17);profileName.setTypeface(null,Typeface.BOLD);profileName.setGravity(Gravity.CENTER);profileCard.addView(profileName);}
        TextView profileNote=text("Visível apenas para membros da família conectados.",12);profileNote.setTextColor(MUTED);profileNote.setGravity(Gravity.CENTER);profileNote.setPadding(0,dp(4),0,dp(14));profileCard.addView(profileNote);
        Button changePhoto=primaryButton("Alterar foto");profileCard.addView(changePhoto,new LinearLayout.LayoutParams(-1,-2));
        changePhoto.setOnClickListener(v->showAvatarOptions());
        settingsRemoveAvatarBtn=button("Remover foto");
        LinearLayout.LayoutParams rmlp=new LinearLayout.LayoutParams(-1,-2);rmlp.topMargin=dp(8);
        profileCard.addView(settingsRemoveAvatarBtn,rmlp);
        settingsRemoveAvatarBtn.setOnClickListener(v->confirmRemoveAvatar());
        refreshSettingsAvatar();
        panel.addView(profileCard,pclp);

        LinearLayout notifCard=card(16,16);
        LinearLayout.LayoutParams nclp=new LinearLayout.LayoutParams(-1,-2);nclp.bottomMargin=dp(14);
        TextView notifHeading=text("Notificações e alertas",14);notifHeading.setTypeface(null,Typeface.BOLD);notifHeading.setTextColor(ACCENT);notifHeading.setPadding(0,0,0,dp(6));notifCard.addView(notifHeading);
        Switch always=styledSwitch("Solicitar resposta sempre",alwaysReply());notifCard.addView(always,new LinearLayout.LayoutParams(-1,-2));
        TextView alwaysDesc=text("Marca automaticamente a solicitação de resposta em novas mensagens. Você pode desmarcar antes de enviar.",12);alwaysDesc.setTextColor(MUTED);alwaysDesc.setPadding(0,0,0,dp(10));notifCard.addView(alwaysDesc);
        always.setOnCheckedChangeListener((v,on)->{Api.prefs(this).edit().putBoolean(alwaysKey(),on).apply();if(!listing&&important!=null)important.setChecked(on);});
        Switch background=styledSwitch("Conexão em segundo plano",Api.prefs(this).getBoolean("background",false));notifCard.addView(background,new LinearLayout.LayoutParams(-1,-2));
        background.setOnCheckedChangeListener((v,on)->{Api.prefs(this).edit().putBoolean("background",on).apply();if(on)startConnection();else stopService(new Intent(this,MessageService.class));});
        if(Api.isAdmin(this)){
            Switch reminders=styledSwitch("Relembrar pedidos de resposta",Api.repeatRequests(this));notifCard.addView(reminders,new LinearLayout.LayoutParams(-1,-2));
            reminders.setOnCheckedChangeListener((v,on)->Api.setRepeatRequests(this,on));
        }
        TextView remDesc=text("Se você sair sem enviar mensagem, o alerta poderá voltar. Fechar adia por 1 minuto (até 2 lembretes).",12);remDesc.setTextColor(MUTED);remDesc.setPadding(0,dp(2),0,dp(12));notifCard.addView(remDesc);
        Button overlays=button("Configurar alertas centrais");LinearLayout.LayoutParams ovLp=new LinearLayout.LayoutParams(-1,-2);ovLp.bottomMargin=dp(8);notifCard.addView(overlays,ovLp);overlays.setOnClickListener(v->showTracked(new AlertDialog.Builder(this).setTitle("Alertas centrais").setMessage("Permissão opcional. Os alertas são dispensáveis e não bloqueiam o tablet.").setPositiveButton("Configurar",(a,b)->startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:"+getPackageName())))).setNegativeButton("Cancelar",null).create()));
        Button diagnostic=button("Diagnóstico das notificações");notifCard.addView(diagnostic,new LinearLayout.LayoutParams(-1,-2));diagnostic.setOnClickListener(v->{
            NotificationManager nm=getSystemService(NotificationManager.class);
            NotificationChannel channel=nm.getNotificationChannel(MessageService.IMPORTANT);
            String details="Notificações: "+(nm.areNotificationsEnabled()?"permitidas":"desativadas")
                +"\nAlertas importantes: "+(channel==null?"canal ainda não criado":channel.getImportance()==NotificationManager.IMPORTANCE_NONE?"desativados":"permitidos")
                +"\nSobreposição: "+(Settings.canDrawOverlays(this)?"permitida":"não permitida")
                +"\nConexão em segundo plano: "+(Api.prefs(this).getBoolean("background",false)?"habilitada":"desabilitada")
                +"\n\nTransporte: HTTPS (long polling). As permissões não garantem entrega quando o sistema interrompe o serviço.";
            showTracked(new AlertDialog.Builder(this).setTitle("Diagnóstico neste aparelho").setMessage(details).setPositiveButton("Fechar",null).create());
        });
        panel.addView(notifCard,nclp);

        LinearLayout privCard=card(16,16);
        LinearLayout.LayoutParams prclp=new LinearLayout.LayoutParams(-1,-2);prclp.bottomMargin=dp(14);
        TextView privHeading=text("Privacidade e segurança",14);privHeading.setTypeface(null,Typeface.BOLD);privHeading.setTextColor(ACCENT);privHeading.setPadding(0,0,0,dp(6));privCard.addView(privHeading);
        Switch screenSecure=styledSwitch("Proteger tela contra capturas",Api.screenSecure(this));privCard.addView(screenSecure,new LinearLayout.LayoutParams(-1,-2));
        TextView secDesc=text("Impede capturas de tela e oculta prévia do aplicativo na troca de telas recentes.",12);secDesc.setTextColor(MUTED);secDesc.setPadding(0,0,0,dp(12));privCard.addView(secDesc);
        Button password=button("Alterar senha");privCard.addView(password,new LinearLayout.LayoutParams(-1,-2));password.setOnClickListener(v->changePassword());
        panel.addView(privCard,prclp);

        LinearLayout sessionsCard=card(16,16);
        LinearLayout.LayoutParams sclp=new LinearLayout.LayoutParams(-1,-2);sclp.bottomMargin=dp(14);
        TextView sessionsHeading=text("Aparelhos conectados",14);sessionsHeading.setTypeface(null,Typeface.BOLD);sessionsHeading.setTextColor(ACCENT);sessionsHeading.setPadding(0,0,0,dp(4));sessionsCard.addView(sessionsHeading);
        LinearLayout sessionsList=vertical();sessionsCard.addView(sessionsList,new LinearLayout.LayoutParams(-1,-2));
        panel.addView(sessionsCard,sclp);
        String myFp=E2eeStore.myDeviceFingerprint(this);
        if(!myFp.isEmpty()){
            LinearLayout fpCard=card(16,16);
            TextView fpTitle=text("Código de segurança deste aparelho",14);fpTitle.setTypeface(null,Typeface.BOLD);fpTitle.setTextColor(ACCENT);fpCard.addView(fpTitle);
            TextView fpCode=text(myFp,18);fpCode.setTypeface(Typeface.MONOSPACE,Typeface.BOLD);fpCode.setGravity(Gravity.CENTER);fpCode.setBackground(roundedStroke(SURFACE_ALT,BORDER,14));fpCode.setPadding(dp(12),dp(10),dp(12),dp(10));
            LinearLayout.LayoutParams fpcLp=new LinearLayout.LayoutParams(-1,-2);fpcLp.topMargin=dp(10);fpcLp.bottomMargin=dp(8);fpCard.addView(fpCode,fpcLp);
            TextView fpHint=text("Criptografia ponta a ponta (E2EE) ativa neste aparelho.",12);fpHint.setTextColor(MUTED);fpCard.addView(fpHint);
            LinearLayout.LayoutParams fplp=new LinearLayout.LayoutParams(-1,-2);fplp.bottomMargin=dp(14);
            panel.addView(fpCard,fplp);
        }
        final Runnable[] reloadSessions=new Runnable[1];
        reloadSessions[0]=()->{
            sessionsList.removeAllViews();
            TextView loadingTxt=text("Carregando aparelhos...",13);loadingTxt.setTextColor(MUTED);loadingTxt.setPadding(0,dp(8),0,dp(4));
            sessionsList.addView(loadingTxt);
            String curSession=Api.token(this);
            io.execute(()->{
                try{
                    JSONObject res=Api.callSession(this,"/v1/sessions",null,curSession);
                    JSONArray arr=res.optJSONArray("sessions");
                    runOnUiThread(()->{
                        if(!logged||!curSession.equals(Api.token(this)))return;
                        sessionsList.removeAllViews();
                        if(arr==null||arr.length()==0){
                            TextView empty=text("Nenhuma sessão ativa encontrada.",13);empty.setTextColor(MUTED);empty.setPadding(0,dp(6),0,dp(4));sessionsList.addView(empty);return;
                        }
                        long nowSec=System.currentTimeMillis()/1000L;
                        for(int i=0;i<arr.length();i++){
                            JSONObject s=arr.optJSONObject(i);if(s==null)continue;
                            long sid=s.optLong("id",0);
                            final String lbl=s.optString("label","Aparelho")+(s.optBoolean("has_e2ee",false)?" 🔐":"");
                            long lastSeen=s.optLong("last_seen",0);
                            boolean isCur=s.optBoolean("current",false);
                            LinearLayout row=new LinearLayout(this);row.setOrientation(LinearLayout.HORIZONTAL);row.setGravity(Gravity.CENTER_VERTICAL);row.setPadding(0,dp(8),0,dp(8));
                            LinearLayout info=vertical();
                            TextView titleV=text(lbl,14);titleV.setTypeface(null,Typeface.BOLD);info.addView(titleV);
                            TextView subV=text(ChatPresentation.formatSessionLastSeen(lastSeen,nowSec),12);subV.setTextColor(MUTED);info.addView(subV);
                            row.addView(info,new LinearLayout.LayoutParams(0,-2,1));
                            if(isCur){
                                TextView badge=text("Este aparelho",12);badge.setTextColor(Color.WHITE);badge.setBackground(rounded(ACTION,10));badge.setPadding(dp(10),dp(6),dp(10),dp(6));
                                row.addView(badge,new LinearLayout.LayoutParams(-2,-2));
                            }else{
                                Button rev=button("Encerrar");rev.setMinHeight(dp(48));rev.setTextSize(13);rev.setPadding(dp(12),0,dp(12),0);
                                rev.setOnClickListener(v->new AlertDialog.Builder(this).setTitle("Encerrar sessão?").setMessage("O aparelho \""+lbl+"\" precisará entrar novamente.").setNegativeButton("Cancelar",null).setPositiveButton("Encerrar",(dd,ww)->io.execute(()->{
                                    try{
                                        Api.callSession(this,"/v1/sessions/revoke",Api.obj("id",sid),curSession);
                                        runOnUiThread(()->{Toast.makeText(this,"Sessão encerrada.",Toast.LENGTH_SHORT).show();reloadSessions[0].run();});
                                    }catch(Exception ex){runOnUiThread(()->error(ex));}
                                })).show());
                                row.addView(rev,new LinearLayout.LayoutParams(-2,-2));
                            }
                            sessionsList.addView(row,new LinearLayout.LayoutParams(-1,-2));
                        }
                    });
                }catch(Exception ex){
                    runOnUiThread(()->{
                        sessionsList.removeAllViews();
                        TextView err=text("Não foi possível carregar os aparelhos.",13);err.setTextColor(MUTED);err.setPadding(0,dp(6),0,dp(4));sessionsList.addView(err);
                    });
                }
            });
        };
        reloadSessions[0].run();
        LinearLayout acctCard=card(16,16);
        TextView acctHeading=text("Conta e aplicativo",14);acctHeading.setTypeface(null,Typeface.BOLD);acctHeading.setTextColor(ACCENT);acctHeading.setPadding(0,0,0,dp(10));acctCard.addView(acctHeading);
        Button sessions=button("Encerrar outras sessões");LinearLayout.LayoutParams sbLp=new LinearLayout.LayoutParams(-1,-2);sbLp.bottomMargin=dp(8);acctCard.addView(sessions,sbLp);sessions.setOnClickListener(v->revokeOtherSessions(reloadSessions[0]));
        Button update=button("Verificar atualização do aplicativo");LinearLayout.LayoutParams upLp=new LinearLayout.LayoutParams(-1,-2);upLp.bottomMargin=dp(8);acctCard.addView(update,upLp);update.setOnClickListener(v->checkUpdate());
        Button logout=button("Sair da conta");logout.setTextColor(0xffffb4ab);acctCard.addView(logout,new LinearLayout.LayoutParams(-1,-2));
        panel.addView(acctCard,new LinearLayout.LayoutParams(-1,-2));
        ScrollView settingsScroll=new ScrollView(this);settingsScroll.setFillViewport(true);
        LinearLayout settingsWrap=vertical();settingsWrap.setGravity(Gravity.CENTER_HORIZONTAL);
        settingsWrap.addView(panel,new LinearLayout.LayoutParams(constrainedWidth(680),-2));
        settingsScroll.addView(settingsWrap);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Configurações").setView(settingsScroll).setPositiveButton("Fechar",null).create();
        screenSecure.setOnCheckedChangeListener((v,on)->{
            Api.setScreenSecure(this,on);
            applyScreenSecurity();
            if(dialog.getWindow()!=null){
                if(on)dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                else dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
            }
        });
        dialog.setOnDismissListener(d->{settingsAvatarSlot=null;settingsRemoveAvatarBtn=null;});
        logout.setOnClickListener(v->{if(busy)return;new AlertDialog.Builder(this).setTitle("Sair da conta?").setMessage("O histórico local será limpo. Mensagens na fila ficam protegidas neste aparelho e poderão ser enviadas quando você entrar novamente na mesma conta.").setNegativeButton("Cancelar",null).setPositiveButton("Sair",(a,w)->{dialog.dismiss();String session=Api.token(this);endLocalSession();io.execute(()->{try{Api.callSession(this,"/v1/logout",Api.obj(),session);}catch(Exception ignored){}});}).show();});
        showTracked(dialog);
    }
    void chat(){
        stopAudio();clearChatTransientState();clearSearchState();historyAnchor=0;jumpToAnchor=false;logged=true;listing=false;lastJson="";loadedTarget=-1;historySnapshot=new JSONArray();currentPinned=null;page();root.setBackgroundColor(CHAT_BG);top=new LinearLayout(this);top.setGravity(Gravity.CENTER_VERTICAL);top.setPadding(dp(8),dp(8),dp(10),dp(8));top.setBackgroundColor(GREEN);top.setElevation(dp(4));
        Button people=iconButton("‹","Conversas",Color.TRANSPARENT);top.addView(people,new LinearLayout.LayoutParams(dp(44),dp(44)));
        chatAvatarSlot=new FrameLayout(this);LinearLayout.LayoutParams avLp=new LinearLayout.LayoutParams(dp(42),dp(42));avLp.leftMargin=dp(2);top.addView(chatAvatarSlot,avLp);
        refreshChatAvatar(avatarVersions.containsKey(target)?avatarVersions.get(target):0L);
        LinearLayout names=vertical();names.setPadding(dp(12),0,dp(6),0);status=text("Família",17);status.setTextColor(INK);status.setTypeface(null,Typeface.BOLD);status.setSingleLine(true);status.setEllipsize(android.text.TextUtils.TruncateAt.END);names.addView(status);
        chatSubtitle=text("FamilyChat",12);chatSubtitle.setTextColor(MUTED);chatSubtitle.setSingleLine(true);chatSubtitle.setEllipsize(android.text.TextUtils.TruncateAt.END);names.addView(chatSubtitle);top.addView(names,new LinearLayout.LayoutParams(0,-2,1));
        if(target>0){Button safety=iconButton("🔐","Código de segurança",Color.TRANSPARENT);safety.setTextSize(18);top.addView(safety,new LinearLayout.LayoutParams(dp(44),dp(44)));safety.setOnClickListener(v->showSafetyNumberDialog());}
        Button search=iconButton("⌕","Buscar mensagens",Color.TRANSPARENT);search.setTextSize(20);top.addView(search,new LinearLayout.LayoutParams(dp(44),dp(44)));search.setOnClickListener(v->searchChat());root.addView(top);
        people.setOnClickListener(v->people());names.setOnClickListener(v->people());
        createSearchBar();
        recentMessages=button("↓ Voltar às mensagens recentes");recentMessages.setTextColor(ACCENT);recentMessages.setTextSize(13);recentMessages.setMinHeight(dp(40));recentMessages.setMinimumHeight(dp(40));recentMessages.setBackground(rippleStroke(SURFACE,BORDER,20));recentMessages.setVisibility(View.GONE);
        LinearLayout.LayoutParams rmBannerLp=new LinearLayout.LayoutParams(-2,-2);rmBannerLp.gravity=Gravity.CENTER_HORIZONTAL;rmBannerLp.setMargins(dp(12),dp(8),dp(12),dp(4));root.addView(recentMessages,rmBannerLp);recentMessages.setOnClickListener(v->closeSearch());
        pinnedBanner=new LinearLayout(this);pinnedBanner.setOrientation(LinearLayout.HORIZONTAL);pinnedBanner.setGravity(Gravity.CENTER_VERTICAL);pinnedBanner.setBackground(roundedStroke(SURFACE,BORDER,16));pinnedBanner.setPadding(dp(12),dp(8),dp(6),dp(8));pinnedBanner.setElevation(dp(2));
        LinearLayout.LayoutParams pblp=new LinearLayout.LayoutParams(-1,-2);pblp.setMargins(dp(10),dp(8),dp(10),dp(2));
        View pinStripe=new View(this);pinStripe.setBackground(rounded(ACCENT,3));
        LinearLayout.LayoutParams pslp=new LinearLayout.LayoutParams(dp(3),dp(34));pslp.rightMargin=dp(10);pinnedBanner.addView(pinStripe,pslp);
        LinearLayout pinnedInfo=vertical();pinnedInfo.setPadding(0,dp(2),dp(6),dp(2));
        pinnedBannerAuthor=text("",12);pinnedBannerAuthor.setTypeface(null,Typeface.BOLD);pinnedBannerAuthor.setTextColor(ACCENT);pinnedBannerAuthor.setSingleLine(true);pinnedBannerAuthor.setEllipsize(android.text.TextUtils.TruncateAt.END);
        pinnedBannerPreview=text("",13);pinnedBannerPreview.setTextColor(MUTED);pinnedBannerPreview.setMaxLines(2);pinnedBannerPreview.setEllipsize(android.text.TextUtils.TruncateAt.END);
        pinnedInfo.addView(pinnedBannerAuthor);pinnedInfo.addView(pinnedBannerPreview);
        pinnedInfo.setOnClickListener(v->{if(currentPinned!=null&&currentPinned.optLong("id",0)>0)jumpToMessage(currentPinned.optLong("id",0));});
        pinnedBanner.addView(pinnedInfo,new LinearLayout.LayoutParams(0,-2,1));
        Button unpinBtn=iconButton("×","Desafixar aviso",Color.TRANSPARENT);unpinBtn.setTextColor(MUTED);
        unpinBtn.setOnClickListener(v->confirmUnpinMessage());
        pinnedBanner.addView(unpinBtn,new LinearLayout.LayoutParams(dp(42),dp(42)));
        pinnedBanner.setVisibility(View.GONE);root.addView(pinnedBanner,pblp);
        FrameLayout scrollWrap=new FrameLayout(this);
        scroll=new ScrollView(this);scroll.setFillViewport(false);messages=vertical();messages.setPadding(dp(10),dp(10),dp(10),dp(10));scroll.addView(messages);
        scrollWrap.addView(scroll,new FrameLayout.LayoutParams(-1,-1));
        scrollBottomBtn=button("↓");scrollBottomBtn.setTextColor(INK);scrollBottomBtn.setTextSize(15);scrollBottomBtn.setTypeface(null,Typeface.BOLD);
        scrollBottomBtn.setMinWidth(dp(46));scrollBottomBtn.setMinimumWidth(dp(46));scrollBottomBtn.setMinHeight(dp(46));scrollBottomBtn.setMinimumHeight(dp(46));
        scrollBottomBtn.setPadding(dp(14),0,dp(14),0);scrollBottomBtn.setBackground(rippleStroke(SURFACE,BORDER,24));scrollBottomBtn.setElevation(dp(6));
        scrollBottomBtn.setContentDescription("Ir para o final da conversa");
        scrollBottomBtn.setVisibility(View.GONE);
        FrameLayout.LayoutParams fblp=new FrameLayout.LayoutParams(-2,dp(46),Gravity.BOTTOM|Gravity.END);
        fblp.setMargins(dp(16),dp(16),dp(16),dp(14));
        scrollWrap.addView(scrollBottomBtn,fblp);
        root.addView(scrollWrap,new LinearLayout.LayoutParams(-1,0,1));
        scroll.setOnScrollChangeListener((v,sx,sy,osx,osy)->updateScrollBottomButton());
        scrollBottomBtn.setOnClickListener(v->{
            if(historyAnchor!=0){returnToRecent();}
            else{
                unseenTailCount=0;updateScrollBottomButton();
                if(scroll!=null&&messages!=null)scroll.smoothScrollTo(0,Math.max(0,messages.getHeight()-scroll.getHeight()));
            }
        });
        replyBar=new LinearLayout(this);replyBar.setOrientation(LinearLayout.HORIZONTAL);replyBar.setGravity(Gravity.CENTER_VERTICAL);replyBar.setBackground(roundedStroke(SURFACE,BORDER,16));replyBar.setPadding(dp(12),dp(8),dp(6),dp(8));
        LinearLayout.LayoutParams rblp=new LinearLayout.LayoutParams(-1,-2);rblp.setMargins(dp(10),dp(4),dp(10),dp(4));
        View accentStripe=new View(this);accentStripe.setBackground(rounded(ACCENT,3));
        LinearLayout.LayoutParams slp=new LinearLayout.LayoutParams(dp(3),dp(34));slp.rightMargin=dp(10);replyBar.addView(accentStripe,slp);
        LinearLayout replyInfo=vertical();replyInfo.setPadding(0,dp(2),dp(6),dp(2));
        replyBarAuthor=text("",13);replyBarAuthor.setTypeface(null,Typeface.BOLD);replyBarAuthor.setTextColor(ACCENT);replyBarAuthor.setSingleLine(true);replyBarAuthor.setEllipsize(android.text.TextUtils.TruncateAt.END);
        replyBarPreview=text("",13);replyBarPreview.setTextColor(MUTED);replyBarPreview.setMaxLines(2);replyBarPreview.setEllipsize(android.text.TextUtils.TruncateAt.END);
        replyInfo.addView(replyBarAuthor);replyInfo.addView(replyBarPreview);
        replyInfo.setOnClickListener(v->{if(reply>0){if(replyFromGroup)openGroupAnchor(reply);else jumpToMessage(reply);}});
        replyBar.addView(replyInfo,new LinearLayout.LayoutParams(0,-2,1));
        Button cancelReply=iconButton("×","Cancelar resposta",Color.TRANSPARENT);cancelReply.setTextColor(MUTED);
        cancelReply.setOnClickListener(v->clearReplyTarget());
        replyBar.addView(cancelReply,new LinearLayout.LayoutParams(dp(42),dp(42)));
        replyBar.setVisibility(View.GONE);root.addView(replyBar,rblp);
        LinearLayout importantRow=new LinearLayout(this);importantRow.setOrientation(LinearLayout.HORIZONTAL);importantRow.setGravity(Gravity.CENTER_VERTICAL);importantRow.setPadding(dp(12),dp(4),dp(12),dp(2));
        important=new CheckBox(this);important.setText("Solicitar resposta");important.setTextSize(12.5f);important.setTextColor(MUTED);important.setChecked(alwaysReply());important.setButtonTintList(ColorStateList.valueOf(ACCENT));important.setMinHeight(dp(36));important.setPadding(dp(4),dp(4),dp(12),dp(4));important.setBackground(roundedStroke(SURFACE,BORDER,18));
        importantRow.addView(important,new LinearLayout.LayoutParams(-2,-2));
        root.addView(importantRow,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.BOTTOM);row.setPadding(dp(10),dp(6),dp(10),dp(10));row.setBackgroundColor(CHAT_BG);
        LinearLayout composer=new LinearLayout(this);composer.setGravity(Gravity.CENTER_VERTICAL);composer.setBackground(roundedStroke(SURFACE,BORDER,26));composer.setPadding(dp(6),dp(4),dp(8),dp(4));
        attachButton=iconButton("＋","Anexar imagem",SURFACE_ALT);attachButton.setTextColor(ACCENT);attachButton.setTextSize(20);composer.addView(attachButton,new LinearLayout.LayoutParams(dp(42),dp(42)));
        input=new EditText(this);input.setHint("Mensagem");input.setHintTextColor(MUTED);input.setTextColor(INK);input.setTextSize(16);input.setBackgroundColor(Color.TRANSPARENT);input.setPadding(dp(12),dp(10),dp(10),dp(10));input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);input.setMaxLines(4);input.setMinHeight(dp(46));composer.addView(input,new LinearLayout.LayoutParams(0,-2,1));row.addView(composer,new LinearLayout.LayoutParams(0,-2,1));
        micButton=iconButton("🎙","Gravar áudio",SURFACE_ALT);micButton.setTextColor(ACCENT);sendButton=iconButton("➤","Enviar mensagem",ACTION);sendButton.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams action=new LinearLayout.LayoutParams(dp(48),dp(48));action.leftMargin=dp(8);row.addView(micButton,action);LinearLayout.LayoutParams action2=new LinearLayout.LayoutParams(dp(48),dp(48));action2.leftMargin=dp(8);row.addView(sendButton,action2);root.addView(row);
        sendButton.setVisibility(View.GONE);
        input.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int a,int c,int f){}
            public void onTextChanged(CharSequence s,int a,int b,int c){
                boolean has=s.toString().trim().length()>0;
                sendButton.setVisibility(has?View.VISIBLE:View.GONE);
                micButton.setVisibility(has?View.GONE:View.VISIBLE);
                if(typingIdleTask!=null){main.removeCallbacks(typingIdleTask);typingIdleTask=null;}
                if(has){
                    final long dest=target;
                    sendTypingState(dest,"typing",false);
                    typingIdleTask=()->sendTypingState(dest,"idle",false);
                    main.postDelayed(typingIdleTask,ChatPresentation.TYPING_IDLE_MS);
                }else{
                    sendTypingState(target,"idle",false);
                }
            }
            public void afterTextChanged(android.text.Editable e){}
        });
        sendButton.setOnClickListener(v->send(sendButton));attachButton.setOnClickListener(v->showAttachOptions());micButton.setOnClickListener(v->requestRecording());
        root.setFocusableInTouchMode(true);root.requestFocus();
        applyIntent();updateTitle();load();if(Api.prefs(this).getBoolean("background",false))startConnection();
    }
    void updateTitle(){if(status!=null)status.setText(targetName);updateReplyBar();}
    void family(){
        final String session=Api.token(this);
        io.execute(()->{try{
            JSONObject data=Api.callSession(this,"/v1/admin/family",null,session);
            runOnUiThread(()->{if(logged&&!isFinishing()&&session.equals(Api.token(this)))showFamily(data);});
        }catch(Exception e){runOnUiThread(()->error(e));}});
    }
    void requestCenter(){
        if(!logged||!listing)return;
        final String session=Api.token(this);
        io.execute(()->{try{
            JSONObject data=Api.callSession(this,"/v1/reply-requests",null,session);
            E2eeStore.decryptArrayInPlace(this,data.optJSONArray("received"));
            E2eeStore.decryptArrayInPlace(this,data.optJSONArray("sent"));
            runOnUiThread(()->{if(logged&&listing&&session.equals(Api.token(this))&&!isFinishing())showRequests(data);});
        }catch(Exception ex){runOnUiThread(()->{if(session.equals(Api.token(this)))error(ex);});}});
    }
    String requestStatus(JSONObject r){
        if(r.optLong("replied")>0)return "Respondida";
        if(r.optInt("disabled")!=0)return "Conta bloqueada";
        if(r.optLong("seen")>0)return "Lida • aguardando resposta";
        if(r.optLong("delivered")>0)return "Entregue • aguardando resposta";
        return "Enviada • aguardando entrega";
    }
    void showRequests(JSONObject data){
        ScrollView sc=new ScrollView(this);LinearLayout panel=vertical();panel.setPadding(dp(18),dp(12),dp(18),dp(14));sc.addView(panel);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Solicitações de resposta").setView(sc).setPositiveButton("Fechar",null).create();
        for(String section:new String[]{"received","sent"}){
            boolean incoming=section.equals("received");JSONArray rows=data.optJSONArray(section);
            TextView title=text(incoming?"Recebidas":"Enviadas",15);title.setTextColor(ACCENT);title.setTypeface(null,Typeface.BOLD);title.setPadding(dp(2),dp(12),0,dp(8));panel.addView(title);
            if(rows==null||rows.length()==0){TextView empty=text("Nenhuma solicitação.",14);empty.setTextColor(MUTED);empty.setPadding(dp(2),0,0,dp(6));panel.addView(empty);continue;}
            for(int j=0;j<rows.length();j++){
                JSONObject r=rows.optJSONObject(j);if(r==null)continue;long mid=r.optLong("id"),dest=r.optLong("target")==0?0:incoming?r.optLong("sender"):r.optLong("target");
                String name=dest==0?"Família":incoming?r.optString("sender_name"):r.optString("recipient_name");
                LinearLayout cardBox=card(14,12);
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.bottomMargin=dp(10);panel.addView(cardBox,lp);
                String who=incoming?"De "+r.optString("sender_name"):"Para "+r.optString("recipient_name");
                TextView person=text(who+(dest==0?" • Família":""),15);person.setTypeface(null,Typeface.BOLD);cardBox.addView(person);
                TextView body=text(r.optString("body"),14);body.setTextColor(INK);body.setMaxLines(3);body.setEllipsize(android.text.TextUtils.TruncateAt.END);body.setPadding(0,dp(4),0,dp(4));cardBox.addView(body);
                TextView state=text(requestStatus(r)+" • "+new SimpleDateFormat("dd/MM HH:mm",Locale.getDefault()).format(new Date(r.optLong("created")*1000)),12);state.setTextColor(r.optLong("replied")>0?ACCENT:0xffffcc80);cardBox.addView(state);
                if(incoming&&r.optLong("replied")==0){Button answer=primaryButton("Responder");answer.setMinHeight(dp(44));answer.setMinimumHeight(dp(44));LinearLayout.LayoutParams alp=new LinearLayout.LayoutParams(-1,-2);alp.topMargin=dp(10);cardBox.addView(answer,alp);answer.setOnClickListener(v->{if(!logged||!listing||busy)return;dialog.dismiss();target=dest;targetName=name;setReplyTarget(mid,ChatPresentation.replyAuthorLabel(false,r.optString("sender_name","")),ChatPresentation.replySnippet("",r.optString("body","")));chat();});}
            }
        }
        TextView info=text("Até 100 registros por seção, com pendências primeiro. Uma resposta vinculada resolve somente o pedido escolhido.",12);info.setTextColor(MUTED);info.setPadding(0,dp(8),0,0);panel.addView(info);
        showTracked(dialog);
    }
    void showFamily(JSONObject data){
        ScrollView sc=new ScrollView(this);sc.setFillViewport(true);LinearLayout panel=vertical();panel.setPadding(dp(18),dp(12),dp(18),dp(14));
        LinearLayout famWrap=vertical();famWrap.setGravity(Gravity.CENTER_HORIZONTAL);
        famWrap.addView(panel,new LinearLayout.LayoutParams(constrainedWidth(680),-2));
        sc.addView(famWrap);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Gerenciar família").setView(sc).setNegativeButton("Fechar",null).create();
        LinearLayout inviteCard=card(16,16);
        TextView invHeading=text("Convide alguém da sua família",15);invHeading.setTypeface(null,Typeface.BOLD);invHeading.setTextColor(ACCENT);invHeading.setPadding(0,0,0,dp(10));inviteCard.addView(invHeading);
        EditText name=field("Nome",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        EditText mail=field("E-mail",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        LinearLayout.LayoutParams fg1=new LinearLayout.LayoutParams(-1,-2);fg1.bottomMargin=dp(10);inviteCard.addView(name,fg1);
        LinearLayout.LayoutParams fg2=new LinearLayout.LayoutParams(-1,-2);fg2.bottomMargin=dp(12);inviteCard.addView(mail,fg2);
        Button create=primaryButton("Gerar convite");inviteCard.addView(create,new LinearLayout.LayoutParams(-1,-2));
        create.setOnClickListener(v->createInvite(dialog,create,name.getText().toString().trim(),mail.getText().toString().trim()));
        LinearLayout.LayoutParams icLp=new LinearLayout.LayoutParams(-1,-2);icLp.bottomMargin=dp(14);panel.addView(inviteCard,icLp);
        TextView membersTitle=text("Usuários da família",15);membersTitle.setTextColor(ACCENT);membersTitle.setTypeface(null,Typeface.BOLD);membersTitle.setPadding(dp(2),dp(4),0,dp(8));panel.addView(membersTitle);
        JSONArray members=data.optJSONArray("members");
        if(members!=null)for(int i=0;i<members.length();i++){
            JSONObject m=members.optJSONObject(i);if(m==null)continue;
            boolean admin=m.optInt("admin")!=0,disabled=m.optInt("disabled")!=0;
            LinearLayout mCard=card(14,12);LinearLayout.LayoutParams mLp=new LinearLayout.LayoutParams(-1,-2);mLp.bottomMargin=dp(10);
            TextView mName=text(m.optString("name")+" • "+(admin?"Administrador":disabled?"Bloqueado":"Ativo"),15);mName.setTypeface(null,Typeface.BOLD);mCard.addView(mName);
            TextView mMail=text(m.optString("email"),13);mMail.setTextColor(MUTED);mMail.setPadding(0,dp(2),0,dp(8));mCard.addView(mMail);
            if(!admin){Button action=button(disabled?"Reativar usuário":"Bloquear usuário");LinearLayout.LayoutParams abLp=new LinearLayout.LayoutParams(-1,-2);abLp.bottomMargin=dp(8);mCard.addView(action,abLp);
                action.setOnClickListener(v->showTracked(new AlertDialog.Builder(this).setTitle(disabled?"Reativar usuário?":"Bloquear usuário?")
                    .setMessage(disabled?"O usuário poderá entrar novamente.":"O acesso e as sessões deste usuário serão revogados.")
                    .setNegativeButton("Voltar",null).setPositiveButton("Confirmar",(d,w)->adminChange(dialog,action,"/v1/admin/member","id",m.optLong("id"),"disabled",!disabled)).create()));
                if(!disabled){Button recovery=button("Gerar código de recuperação");mCard.addView(recovery,new LinearLayout.LayoutParams(-1,-2));recovery.setOnClickListener(v->issueRecovery(m.optLong("id"),m.optString("name")));}}
            panel.addView(mCard,mLp);
        }
        TextView invitesTitle=text("Convites",15);invitesTitle.setTextColor(ACCENT);invitesTitle.setTypeface(null,Typeface.BOLD);invitesTitle.setPadding(dp(2),dp(6),0,dp(8));panel.addView(invitesTitle);
        JSONArray invites=data.optJSONArray("invites");
        if(invites==null||invites.length()==0){TextView noInv=text("Nenhum convite pendente.",14);noInv.setTextColor(MUTED);panel.addView(noInv);}
        else for(int i=0;i<invites.length();i++){
            JSONObject invite=invites.optJSONObject(i);if(invite==null)continue;
            String email=invite.optString("email"),person=invite.optString("name");
            boolean expired=invite.optLong("expires")<=System.currentTimeMillis()/1000;
            LinearLayout iCard=card(14,12);LinearLayout.LayoutParams iLp=new LinearLayout.LayoutParams(-1,-2);iLp.bottomMargin=dp(10);
            TextView iTitle=text((person.isEmpty()?email:person)+" • "+(expired?"Expirado":"Pendente"),15);iTitle.setTypeface(null,Typeface.BOLD);iCard.addView(iTitle);
            if(!person.isEmpty()){TextView iMail=text(email,13);iMail.setTextColor(MUTED);iMail.setPadding(0,dp(2),0,dp(8));iCard.addView(iMail);}
            LinearLayout actions=new LinearLayout(this);Button resend=button("Reenviar"),cancel=button("Cancelar");cancel.setTextColor(0xffffb4ab);
            LinearLayout.LayoutParams rLp=new LinearLayout.LayoutParams(0,-2,1);rLp.rightMargin=dp(6);
            LinearLayout.LayoutParams cLp=new LinearLayout.LayoutParams(0,-2,1);cLp.leftMargin=dp(6);
            actions.addView(resend,rLp);actions.addView(cancel,cLp);iCard.addView(actions);
            resend.setOnClickListener(v->showTracked(new AlertDialog.Builder(this).setTitle("Renovar convite?").setMessage("O código anterior deixará de funcionar.").setNegativeButton("Voltar",null).setPositiveButton("Renovar",(d,w)->createInvite(dialog,resend,person.isEmpty()?email.split("@")[0]:person,email)).create()));
            cancel.setOnClickListener(v->showTracked(new AlertDialog.Builder(this).setTitle("Cancelar convite?").setNegativeButton("Voltar",null).setPositiveButton("Cancelar convite",(d,w)->adminChange(dialog,cancel,"/v1/admin/cancel","email",email)).create()));
            panel.addView(iCard,iLp);
        }
        showTracked(dialog);
    }
    void createInvite(AlertDialog dialog,Button action,String name,String email){
        if(!logged||!Api.isAdmin(this))return;
        if(name.isEmpty()||email.isEmpty()){Toast.makeText(this,"Informe nome e e-mail",Toast.LENGTH_SHORT).show();return;}
        action.setEnabled(false);String session=Api.token(this);
        io.execute(()->{try{
            JSONObject invite=Api.callSession(this,"/v1/admin/invite",Api.obj("name",name,"email",email),session);
            runOnUiThread(()->{action.setEnabled(true);if(!logged||isFinishing()||!session.equals(Api.token(this)))return;dialog.dismiss();shareInvite(invite);});
        }catch(Exception e){runOnUiThread(()->{action.setEnabled(true);error(e);});}});
    }
    void adminChange(AlertDialog dialog,Button action,String path,Object... args){
        if(!logged||!Api.isAdmin(this))return;
        action.setEnabled(false);String session=Api.token(this);
        io.execute(()->{try{
            Api.callSession(this,path,Api.obj(args),session);
            runOnUiThread(()->{dialog.dismiss();if(logged&&session.equals(Api.token(this)))family();});
        }catch(Exception e){runOnUiThread(()->{action.setEnabled(true);error(e);});}});
    }
    void shareInvite(JSONObject invite){
        String email=invite.optString("email"),code=invite.optString("code");
        String message="Olá, "+invite.optString("name")+"! Você recebeu um convite para o FamilyChat.\n\nBaixe o aplicativo em https://familychat.dataevo.com.br/\nToque em Tenho um convite e cadastre-se com o e-mail "+email+".\nCódigo: "+code+"\n\nEste convite é individual e expira em 72 horas. Não compartilhe com terceiros.";
        String session=Api.token(this);showTracked(new AlertDialog.Builder(this).setTitle("Convite criado • válido por 72 horas")
            .setItems(new String[]{"Compartilhar (WhatsApp ou outros)","Enviar por e-mail","Copiar convite"},(d,w)->{
                if(!logged||!session.equals(Api.token(this)))return;
                try{
                    if(w==0){Intent share=new Intent(Intent.ACTION_SEND);share.setType("text/plain");share.putExtra(Intent.EXTRA_TEXT,message);startActivity(Intent.createChooser(share,"Compartilhar convite"));}
                    if(w==1){Intent mail=new Intent(Intent.ACTION_SENDTO,Uri.parse("mailto:"+Uri.encode(email)+"?subject="+Uri.encode("Convite FamilyChat")+"&body="+Uri.encode(message)));startActivity(mail);}
                    if(w==2){android.content.ClipboardManager clipboard=getSystemService(android.content.ClipboardManager.class);ClipData clip=ClipData.newPlainText("Convite FamilyChat",message);if(Build.VERSION.SDK_INT>=33){android.os.PersistableBundle extras=new android.os.PersistableBundle();extras.putBoolean("android.content.extra.IS_SENSITIVE",true);clip.getDescription().setExtras(extras);}clipboard.setPrimaryClip(clip);Toast.makeText(this,"Convite copiado",Toast.LENGTH_SHORT).show();}
                }catch(ActivityNotFoundException e){Toast.makeText(this,"Nenhum aplicativo disponível para enviar. Renove o convite para compartilhar novamente.",Toast.LENGTH_LONG).show();}
                family();
            }).setNegativeButton("Fechar",(d,w)->{if(logged&&session.equals(Api.token(this)))family();}).create());
    }
    void people(){
        if(busy)return;
        stopTypingSilently();
        if(input!=null){android.view.inputmethod.InputMethodManager keyboard=getSystemService(android.view.inputmethod.InputMethodManager.class);keyboard.hideSoftInputFromWindow(input.getWindowToken(),0);}
        stopAudio();logged=true;listing=true;messages=null;scroll=null;input=null;important=null;replyBar=null;replyBarAuthor=null;replyBarPreview=null;currentPinned=null;pinnedBanner=null;pinnedBannerAuthor=null;pinnedBannerPreview=null;chatSubtitle=null;chatAvatarSlot=null;scrollBottomBtn=null;clearReplyTarget();clearChatTransientState();listJson="";page();root.setBackgroundColor(BG);
        LinearLayout header=new LinearLayout(this);header.setPadding(dp(16),dp(10),dp(10),dp(10));header.setBackgroundColor(GREEN);header.setGravity(Gravity.CENTER_VERTICAL);header.setElevation(dp(4));
        LinearLayout.LayoutParams brandParams=new LinearLayout.LayoutParams(dp(42),dp(42));brandParams.rightMargin=dp(12);header.addView(brandLogo(),brandParams);
        TextView title=text("FamilyChat",21);title.setTextColor(INK);title.setTypeface(null,Typeface.BOLD);header.addView(title,new LinearLayout.LayoutParams(0,dp(44),1));title.setGravity(Gravity.CENTER_VERTICAL);
        Button settingsButton=iconButton("⋮","Menu de opções",Color.TRANSPARENT);header.addView(settingsButton,new LinearLayout.LayoutParams(dp(44),dp(44)));root.addView(header);
        final boolean[] admin={false};
        settingsButton.setOnClickListener(v->{if(!logged||!listing)return;PopupMenu menu=new PopupMenu(this,settingsButton);menu.getMenu().add(0,3,0,"Solicitações de resposta");menu.getMenu().add(0,1,1,"Configurações");if(admin[0])menu.getMenu().add(0,2,2,"Gerenciar família");menu.getMenu().add(0,4,3,"Sobre");menu.setOnMenuItemClickListener(item->{if(item.getItemId()==3){requestCenter();return true;}if(item.getItemId()==1){settings();return true;}if(item.getItemId()==2&&admin[0]){family();return true;}if(item.getItemId()==4){about();return true;}return false;});menu.show();});
        TextView section=text("Conversas",14);section.setTextColor(ACCENT);section.setTypeface(null,Typeface.BOLD);section.setLetterSpacing(0.04f);section.setPadding(dp(18),dp(14),dp(18),dp(8));root.addView(section);
        ScrollView list=new ScrollView(this);conversationRows=vertical();conversationRows.setPadding(dp(10),dp(2),dp(10),dp(16));list.addView(conversationRows);root.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        TextView loading=text("Carregando conversas…",14);loading.setPadding(dp(16),dp(16),dp(16),dp(16));conversationRows.addView(loading);
        LinearLayout current=conversationRows;String session=Api.token(this);
        io.execute(()->{try{
            JSONObject me=Api.callSession(this,"/v1/me",null,session);
            E2eeStore.ensurePublished(this,session,me);
            boolean allowed=me.optBoolean("admin");
            boolean encRest=me.optBoolean("encryption_at_rest",false);
            String nameVal=me.optString("name","");
            long avVal=me.optLong("avatar_updated",0);
            long uid=Api.prefs(this).getLong("uid",0);
            Api.cacheRole(this,session,allowed);
            runOnUiThread(()->{if(logged&&session.equals(Api.token(this))){myName=nameVal;myAvatarUpdated=avVal;serverEncryptedAtRest=encRest;avatarVersions.put(uid,avVal);refreshSettingsAvatar();if(listing&&conversationRows==current)admin[0]=allowed;}});
        }catch(Exception ignored){}});
        loadConversations();
    }
    void loadConversations(){
        if(!logged||!listing||listFetching)return;listFetching=true;String token=Api.token(this);long uid=Api.prefs(this).getLong("uid",0);LinearLayout current=conversationRows;
        io.execute(()->{try{
            JSONArray cached=LocalHistory.get(this,token,uid,-1);
            if(cached!=null){for(int i=0;i<cached.length();i++){JSONObject item=cached.optJSONObject(i);if(item!=null)E2eeStore.decryptMessageInPlace(this,item.optJSONObject("last"));}}
            if(cached!=null)runOnUiThread(()->{if(logged&&listing&&current==conversationRows&&token.equals(Api.token(this))&&listJson.isEmpty())renderConversations(cached);});
            JSONArray list=Api.callSession(this,"/v1/conversations",null,token).getJSONArray("conversations");
            for(int i=0;i<list.length();i++){JSONObject item=list.optJSONObject(i);if(item!=null)E2eeStore.decryptMessageInPlace(this,item.optJSONObject("last"));}
            LocalHistory.put(this,token,uid,-1,list);
            runOnUiThread(()->{listFetching=false;if(logged&&listing&&current==conversationRows&&token.equals(Api.token(this)))renderConversations(list);});
        }catch(Exception e){runOnUiThread(()->{listFetching=false;if(!logged||!listing||current!=conversationRows||!token.equals(Api.token(this)))return;if(e instanceof Api.Failure&&((Api.Failure)e).status==401){endLocalSession();}else if(listJson.isEmpty()){current.removeAllViews();TextView retry=text("Sem conexão • toque para tentar novamente",15);retry.setPadding(dp(16),dp(16),dp(16),dp(16));current.addView(retry);retry.setOnClickListener(v->loadConversations());}});}});
    }
    void renderConversations(JSONArray list){
        String raw=list.toString();if(raw.equals(listJson))return;listJson=raw;conversationRows.removeAllViews();long uid=Api.prefs(this).getLong("uid",0);
        for(int i=0;i<list.length();i++){
            JSONObject c=list.optJSONObject(i);if(c==null)continue;long id=c.optLong("id");String name=c.optString("name");int unread=c.optInt("unread");long avUp=c.optLong("avatar_updated",0);avatarVersions.put(id,avUp);JSONObject last=c.optJSONObject("last");
            LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);row.setPadding(dp(14),dp(12),dp(14),dp(12));row.setBackground(rippleRounded(SURFACE,18));
            View avatar=contactAvatar(id,name,22,avUp);row.addView(avatar,new LinearLayout.LayoutParams(dp(54),dp(54)));
            LinearLayout middle=vertical();middle.setPadding(dp(14),0,dp(10),0);TextView title=text(name,16);title.setTypeface(null,Typeface.BOLD);title.setTextColor(INK);middle.addView(title);
            String preview=last==null?(id==0?"Grupo da família":"Iniciar conversa"):ChatPresentation.conversationPreview(last.optString("media_kind",""),last.optString("body",""),last.optLong("sender")==uid,id==0,last.optString("sender_name",""));
            TextView detail=text(preview,14);detail.setTextColor(MUTED);detail.setSingleLine(true);detail.setEllipsize(android.text.TextUtils.TruncateAt.END);detail.setPadding(0,dp(3),0,0);middle.addView(detail);row.addView(middle,new LinearLayout.LayoutParams(0,-2,1));
            LinearLayout right=vertical();right.setGravity(Gravity.END);if(last!=null){long when=last.optLong("created")*1000;String fmt=new SimpleDateFormat("yyyyMMdd",Locale.getDefault()).format(new Date(when)).equals(new SimpleDateFormat("yyyyMMdd",Locale.getDefault()).format(new Date()))?"HH:mm":"dd/MM";TextView time=text(new SimpleDateFormat(fmt,Locale.getDefault()).format(new Date(when)),12);time.setTextColor(unread>0?ACCENT:MUTED);right.addView(time);}
            if(unread>0){TextView count=text(unread>99?"99+":String.valueOf(unread),12);count.setTextColor(BG);count.setTypeface(null,Typeface.BOLD);count.setGravity(Gravity.CENTER);count.setMinWidth(dp(24));count.setBackground(rounded(ACCENT,14));count.setPadding(dp(7),0,dp(7),0);LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-2,dp(24));cp.topMargin=dp(6);right.addView(count,cp);}
            row.addView(right);row.setOnClickListener(v->{target=id;targetName=name;clearReplyTarget();chat();});
            LinearLayout.LayoutParams rowLp=new LinearLayout.LayoutParams(-1,-2);rowLp.bottomMargin=dp(7);
            conversationRows.addView(row,rowLp);
        }
    }
    void about(){
        LinearLayout panel=vertical();panel.setGravity(Gravity.CENTER_HORIZONTAL);panel.setPadding(dp(24),dp(20),dp(24),dp(16));
        ImageView logo=brandLogo();panel.addView(logo,new LinearLayout.LayoutParams(dp(112),dp(112)));
        TextView name=text("FamilyChat",24);name.setGravity(Gravity.CENTER);name.setTypeface(null,Typeface.BOLD);name.setTextColor(ACCENT);name.setPadding(0,dp(16),0,dp(8));panel.addView(name,new LinearLayout.LayoutParams(-1,-2));
        String version;
        try{version=getPackageManager().getPackageInfo(getPackageName(),0).versionName;}catch(PackageManager.NameNotFoundException e){version="Indisponível";}
        TextView installed=text("Versão "+version,16);installed.setGravity(Gravity.CENTER);panel.addView(installed,new LinearLayout.LayoutParams(-1,-2));
        TextView date=text("Data da versão: "+getString(R.string.familychat_release_date),14);date.setGravity(Gravity.CENTER);date.setTextColor(MUTED);date.setPadding(0,dp(8),0,0);panel.addView(date,new LinearLayout.LayoutParams(-1,-2));
        if(serverEncryptedAtRest){
            TextView enc=text("Proteção no servidor: dados cifrados em repouso",13);enc.setGravity(Gravity.CENTER);enc.setTextColor(MUTED);enc.setPadding(0,dp(8),0,0);panel.addView(enc,new LinearLayout.LayoutParams(-1,-2));
        }
        String myFp=E2eeStore.myDeviceFingerprint(this);
        if(!myFp.isEmpty()){
            TextView e2eeLbl=text("Criptografia ponta a ponta (E2EE): ativa",13);e2eeLbl.setGravity(Gravity.CENTER);e2eeLbl.setTextColor(ACCENT);e2eeLbl.setPadding(0,dp(8),0,0);panel.addView(e2eeLbl,new LinearLayout.LayoutParams(-1,-2));
            TextView fpLbl=text("Código deste aparelho: "+myFp,13);fpLbl.setGravity(Gravity.CENTER);fpLbl.setTypeface(Typeface.MONOSPACE);fpLbl.setTextColor(MUTED);fpLbl.setPadding(0,dp(4),0,0);panel.addView(fpLbl,new LinearLayout.LayoutParams(-1,-2));
        }
        showTracked(new AlertDialog.Builder(this).setTitle("Sobre").setView(panel).setPositiveButton("Fechar",null).create());
    }
    void showSafetyNumberDialog(){
        if(!logged||listing||target<=0)return;
        final long dest=target;final String peerName=targetName;final long uid=Api.prefs(this).getLong("uid",0);final String session=Api.token(this);
        io.execute(()->{try{
            JSONObject kd=Api.callSession(this,"/v1/keys?target="+dest,null,session);
            JSONArray devs=kd.optJSONArray("devices");
            JSONArray unenc=kd.optJSONArray("unencrypted_members");
            java.util.ArrayList<String> myKids=new java.util.ArrayList<>(),peerKids=new java.util.ArrayList<>();
            java.util.ArrayList<String> devLines=new java.util.ArrayList<>();
            if(devs!=null){
                for(int i=0;i<devs.length();i++){
                    JSONObject d=devs.optJSONObject(i);if(d==null)continue;
                    long duid=d.optLong("uid",0);String dkid=d.optString("kid","");String spki=d.optString("pub_spki","");String lbl=d.optString("label","Aparelho");
                    if(duid==uid)myKids.add(dkid);else if(duid==dest)peerKids.add(dkid);
                    try{
                        String fp=E2eeCrypto.deviceFingerprint(duid,dkid,E2eeCrypto.fromB64Url(spki));
                        devLines.add((duid==uid?"Você":peerName)+" · "+lbl+"\n"+fp);
                    }catch(Exception ignored){}
                }
            }
            String code="";
            if((unenc==null||unenc.length()==0)&&!myKids.isEmpty()&&!peerKids.isEmpty()){
                code=E2eeCrypto.safetyNumber(uid,myKids,dest,peerKids);
            }
            final String finalCode=code;
            runOnUiThread(()->{
                if(!logged||listing||target!=dest||!session.equals(Api.token(this))||isFinishing())return;
                LinearLayout panel=vertical();panel.setPadding(dp(18),dp(10),dp(18),dp(8));
                if(finalCode.isEmpty()){
                    panel.addView(text("A criptografia ponta a ponta será ativada automaticamente assim que ambos estiverem na versão 1.8.0 ou superior.",14));
                }else{
                    TextView desc=text("Compare este código com "+peerName+" para confirmar a criptografia ponta a ponta:",13);desc.setTextColor(MUTED);panel.addView(desc);
                    TextView codeView=text(finalCode,20);codeView.setTypeface(Typeface.MONOSPACE,Typeface.BOLD);codeView.setGravity(Gravity.CENTER);codeView.setBackground(rounded(SURFACE,12));codeView.setPadding(dp(12),dp(12),dp(12),dp(12));
                    LinearLayout.LayoutParams clp=new LinearLayout.LayoutParams(-1,-2);clp.topMargin=dp(10);clp.bottomMargin=dp(10);panel.addView(codeView,clp);
                    for(String line:devLines){
                        TextView dv=text(line,12);dv.setTypeface(Typeface.MONOSPACE);dv.setTextColor(MUTED);dv.setPadding(0,dp(4),0,dp(4));panel.addView(dv);
                    }
                }
                showTracked(new AlertDialog.Builder(this).setTitle("Código de segurança").setView(panel).setPositiveButton("Fechar",null).create());
            });
        }catch(Exception e){runOnUiThread(()->{if(session.equals(Api.token(this)))error(e);});}});
    }
    void checkUpdate(){
        io.execute(()->{try{
            JSONObject version=Api.call(this,"/v1/version",null,false);
            long installed=getPackageManager().getPackageInfo(getPackageName(),0).versionCode;
            runOnUiThread(()->{if(isFinishing())return;
                if(version.optLong("version_code")>installed&&version.optBoolean("apk_available")){
                    new AlertDialog.Builder(this).setTitle("Atualização disponível").setMessage("FamilyChat "+version.optString("version")+". Instale sobre a versão atual para preservar seus dados.").setNegativeButton("Depois",null).setPositiveButton("Baixar",(d,w)->startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse("https://familychat.dataevo.com.br/download/familychat.apk")))).show();
                }else new AlertDialog.Builder(this).setTitle("Atualização").setMessage("Nenhuma atualização disponível.").setPositiveButton("Fechar",null).show();
            });
        }catch(Exception e){runOnUiThread(()->error(e));}});
    }
    void createSearchBar(){
        searchBar=new LinearLayout(this);searchBar.setGravity(Gravity.CENTER_VERTICAL);searchBar.setBackground(roundedStroke(SURFACE,BORDER,18));searchBar.setPadding(dp(6),dp(4),dp(6),dp(4));
        Button back=iconButton("‹","Fechar busca",Color.TRANSPARENT);searchBar.addView(back,new LinearLayout.LayoutParams(dp(42),dp(42)));back.setOnClickListener(v->closeSearch());
        searchInput=new EditText(this);searchInput.setHint("Buscar na conversa");searchInput.setHintTextColor(MUTED);searchInput.setTextColor(INK);searchInput.setTextSize(15.5f);searchInput.setSingleLine(true);searchInput.setBackgroundColor(Color.TRANSPARENT);searchInput.setPadding(dp(8),dp(8),dp(8),dp(8));searchInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        searchInput.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(120)});
        searchBar.addView(searchInput,new LinearLayout.LayoutParams(0,dp(44),1));
        searchCount=text("",12);searchCount.setTextColor(MUTED);searchCount.setGravity(Gravity.CENTER);searchCount.setPadding(dp(4),0,dp(4),0);searchBar.addView(searchCount,new LinearLayout.LayoutParams(-2,dp(44)));
        searchOlder=iconButton("↑","Resultado anterior, mais antigo",Color.TRANSPARENT);searchNewer=iconButton("↓","Próximo resultado, mais recente",Color.TRANSPARENT);
        searchBar.addView(searchOlder,new LinearLayout.LayoutParams(dp(42),dp(42)));searchBar.addView(searchNewer,new LinearLayout.LayoutParams(dp(42),dp(42)));
        searchOlder.setOnClickListener(v->moveSearch(-1));searchNewer.setOnClickListener(v->moveSearch(1));
        searchInput.addTextChangedListener(new android.text.TextWatcher(){public void beforeTextChanged(CharSequence s,int start,int count,int after){}public void onTextChanged(CharSequence s,int start,int before,int count){scheduleSearch(s.toString().trim(),false);}public void afterTextChanged(android.text.Editable e){}});
        searchInput.setOnEditorActionListener((v,action,event)->{if(action!=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)return false;hideSearchKeyboard();String q=searchInput.getText().toString().trim();if(!q.equals(searchTerm)||searchHits.isEmpty())scheduleSearch(q,true);else if(searchIndex>=0)openSearchResult(searchHits.get(searchIndex));return true;});
        searchBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams sblp=new LinearLayout.LayoutParams(-1,-2);sblp.setMargins(dp(10),dp(8),dp(10),dp(4));
        root.addView(searchBar,sblp);updateSearchControls("");
    }
    void searchChat(){
        top.setVisibility(View.GONE);searchBar.setVisibility(View.VISIBLE);searchInput.requestFocus();
        ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(searchInput,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
    }
    void hideSearchKeyboard(){
        if(searchInput!=null)((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(searchInput.getWindowToken(),0);
    }
    void clearSearchState(){
        searchGeneration++;if(searchPending!=null)main.removeCallbacks(searchPending);searchPending=null;
        searchHits.clear();searchIndex=-1;searchTerm="";
    }
    void closeSearch(){
        hideSearchKeyboard();searchBar.setVisibility(View.GONE);top.setVisibility(View.VISIBLE);clearSearchState();
        searchInput.setText("");updateSearchControls("");returnToRecent();root.requestFocus();
    }
    void updateSearchControls(String label){
        searchCount.setText(label);boolean older=searchIndex>0,newer=searchIndex>=0&&searchIndex<searchHits.size()-1;
        searchOlder.setEnabled(older);searchOlder.setAlpha(older?1f:.35f);searchNewer.setEnabled(newer);searchNewer.setAlpha(newer?1f:.35f);
    }
    void scheduleSearch(String q,boolean immediate){
        if(searchBar.getVisibility()!=View.VISIBLE)return;
        clearSearchState();if(historyAnchor!=0)returnToRecent();
        updateSearchControls(q.isEmpty()?"":"…");if(q.isEmpty())return;
        final int generation=searchGeneration;final long dest=target;final String session=Api.token(this);final ScrollView current=scroll;
        searchPending=()->io.execute(()->{
            try{
                JSONArray hits=Api.callSession(this,"/v1/search",Api.obj("target",dest,"query",q),session).getJSONArray("messages");
                runOnUiThread(()->{
                    if(!validSearch(generation,dest,session,current))return;
                    searchTerm=q;
                    java.util.TreeSet<Long> merged=new java.util.TreeSet<>();
                    for(int i=0;i<hits.length();i++){JSONObject hit=hits.optJSONObject(i);if(hit!=null&&hit.optLong("id")>0)merged.add(hit.optLong("id"));}
                    String qLow=q.toLowerCase(Locale.ROOT);
                    for(int i=0;i<historySnapshot.length();i++){
                        JSONObject row=historySnapshot.optJSONObject(i);
                        if(row!=null&&!row.optBoolean("deleted",false)&&row.optBoolean("e2ee_active",false)&&!row.optBoolean("e2ee_unavailable",false)){
                            if(row.optString("body","").toLowerCase(Locale.ROOT).contains(qLow)&&row.optLong("id")>0)merged.add(row.optLong("id"));
                        }
                    }
                    searchHits.addAll(merged);
                    if(searchHits.isEmpty()){updateSearchControls("0");return;}
                    searchIndex=searchHits.size()-1;showSearchHit();
                });
            }catch(Exception e){runOnUiThread(()->{if(validSearch(generation,dest,session,current)){updateSearchControls("!");error(e);}});}
        });
        main.postDelayed(searchPending,immediate?0:350);
    }
    boolean validSearch(int generation,long dest,String session,ScrollView current){
        return logged&&!listing&&target==dest&&scroll==current&&searchGeneration==generation&&searchBar.getVisibility()==View.VISIBLE&&session.equals(Api.token(this));
    }
    void moveSearch(int direction){
        int next=searchIndex+direction;if(next<0||next>=searchHits.size())return;
        hideSearchKeyboard();searchIndex=next;showSearchHit();
    }
    void showSearchHit(){
        updateSearchControls((searchHits.size()-searchIndex)+"/"+searchHits.size());openSearchResult(searchHits.get(searchIndex));
    }
    void highlightSearch(TextView view,String body){
        if(searchTerm.isEmpty())return;
        android.text.SpannableString marked=new android.text.SpannableString(body);
        for(int i=0;i+searchTerm.length()<=body.length();){
            if(body.regionMatches(true,i,searchTerm,0,searchTerm.length())){
                int end=i+searchTerm.length();
                marked.setSpan(new android.text.style.BackgroundColorSpan(0xffffd54f),i,end,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                marked.setSpan(new android.text.style.ForegroundColorSpan(0xff17272d),i,end,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);i=end;
            }else i++;
        }
        view.setText(marked);
    }
    void openSearchResult(long mid){
        if(mid<=0)return;
        historyAnchor=mid;jumpToAnchor=true;lastJson="";
        recentMessages.setVisibility(View.VISIBLE);
        load();
    }
    void returnToRecent(){
        historyAnchor=0;jumpToAnchor=false;lastJson="";loadedTarget=-1;
        hasMoreOlder=false;loadingOlder=false;preservePrependScroll=false;
        recentMessages.setVisibility(View.GONE);
        load();
    }
    void captureMediaTarget(){mediaTarget=target;mediaReply=reply;mediaImportant=important.isChecked();mediaSession=Api.token(this);mediaDraft=input==null?"":input.getText().toString().trim();}
    void showAttachOptions(){
        if(busy||!logged||listing)return;
        LinearLayout panel=vertical();panel.setPadding(dp(16),dp(8),dp(16),dp(8));
        final AlertDialog[] holder=new AlertDialog[1];
        Button cam=button("📷 Tirar foto");cam.setMinHeight(dp(48));panel.addView(cam,new LinearLayout.LayoutParams(-1,-2));
        Button gal=button("🖼 Escolher da galeria");gal.setMinHeight(dp(48));LinearLayout.LayoutParams glp=new LinearLayout.LayoutParams(-1,-2);glp.topMargin=dp(6);panel.addView(gal,glp);
        cam.setOnClickListener(v->{if(holder[0]!=null)holder[0].dismiss();takePhoto(false);});
        gal.setOnClickListener(v->{if(holder[0]!=null)holder[0].dismiss();pickImage(false);});
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Anexar foto").setView(panel).setNegativeButton("Cancelar",null).create();
        holder[0]=dialog;
        showTracked(dialog);
    }
    void showAvatarOptions(){
        if(!logged)return;
        LinearLayout panel=vertical();panel.setPadding(dp(16),dp(8),dp(16),dp(8));
        final AlertDialog[] holder=new AlertDialog[1];
        Button cam=button("📷 Tirar foto");cam.setMinHeight(dp(48));panel.addView(cam,new LinearLayout.LayoutParams(-1,-2));
        Button gal=button("🖼 Escolher da galeria");gal.setMinHeight(dp(48));LinearLayout.LayoutParams glp=new LinearLayout.LayoutParams(-1,-2);glp.topMargin=dp(6);panel.addView(gal,glp);
        cam.setOnClickListener(v->{if(holder[0]!=null)holder[0].dismiss();takePhoto(true);});
        gal.setOnClickListener(v->{if(holder[0]!=null)holder[0].dismiss();pickImage(true);});
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Foto de perfil").setView(panel).setNegativeButton("Cancelar",null).create();
        holder[0]=dialog;
        showTracked(dialog);
    }
    void pickImage(boolean forAvatar){
        if(!forAvatar){if(busy)return;captureMediaTarget();}
        Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT);i.setType("image/*");i.addCategory(Intent.CATEGORY_OPENABLE);
        try{choosingImage=true;startActivityForResult(i,forAvatar?24:20);}catch(ActivityNotFoundException e){choosingImage=false;error(e);}
    }
    void takePhoto(boolean forAvatar){
        if(!forAvatar){if(busy)return;captureMediaTarget();}
        File file;
        try{file=CaptureProvider.createTempPhoto(this);}catch(IOException e){error(e);return;}
        Uri uri=CaptureProvider.uriFor(this,file);
        Intent i=new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        i.putExtra(MediaStore.EXTRA_OUTPUT,uri);
        i.setClipData(ClipData.newRawUri("photo",uri));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        pendingCameraFile=file;
        pendingCameraForAvatar=forAvatar;
        choosingImage=true;
        try{
            startActivityForResult(i,forAvatar?25:23);
        }catch(ActivityNotFoundException e){
            choosingImage=false;
            pendingCameraFile=null;
            file.delete();
            Toast.makeText(this,"Nenhum aplicativo de câmera disponível",Toast.LENGTH_LONG).show();
        }
    }
    byte[] prepareImageBytes(Uri uri,int maxSide,boolean squareCrop,int maxBytes) throws IOException {
        int orientation=android.media.ExifInterface.ORIENTATION_NORMAL;
        try(InputStream ein=getContentResolver().openInputStream(uri)){
            if(ein!=null)orientation=new android.media.ExifInterface(ein).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,android.media.ExifInterface.ORIENTATION_NORMAL);
        }catch(Exception ignored){}
        BitmapFactory.Options options=new BitmapFactory.Options();options.inJustDecodeBounds=true;
        try(InputStream in=getContentResolver().openInputStream(uri)){if(in!=null)BitmapFactory.decodeStream(in,null,options);}
        if(options.outWidth<=0||options.outHeight<=0)throw new IOException("Imagem inválida");
        options.inSampleSize=1;
        while(Math.max(options.outWidth,options.outHeight)/options.inSampleSize>maxSide*2)options.inSampleSize*=2;
        options.inJustDecodeBounds=false;
        Bitmap bitmap;
        try(InputStream in=getContentResolver().openInputStream(uri)){if(in==null)throw new IOException("Não foi possível abrir a imagem");bitmap=BitmapFactory.decodeStream(in,null,options);}
        if(bitmap==null)throw new IOException("Não foi possível abrir a imagem");
        try{
            int rot=ChatPresentation.exifRotationDegrees(orientation);
            boolean flip=ChatPresentation.exifFlipHorizontal(orientation);
            if(rot!=0||flip){
                android.graphics.Matrix mx=new android.graphics.Matrix();
                if(rot!=0)mx.postRotate(rot);
                if(flip)mx.postScale(-1f,1f);
                Bitmap transformed=Bitmap.createBitmap(bitmap,0,0,bitmap.getWidth(),bitmap.getHeight(),mx,true);
                if(transformed!=bitmap){bitmap.recycle();bitmap=transformed;}
            }
            if(squareCrop){
                int[] bounds=ChatPresentation.centerCropSquareBounds(bitmap.getWidth(),bitmap.getHeight());
                if(bounds[2]<=0)throw new IOException("Imagem inválida");
                if(bounds[0]>0||bounds[1]>0||bounds[2]!=bitmap.getWidth()||bounds[2]!=bitmap.getHeight()){
                    Bitmap cropped=Bitmap.createBitmap(bitmap,bounds[0],bounds[1],bounds[2],bounds[2]);
                    if(cropped!=bitmap){bitmap.recycle();bitmap=cropped;}
                }
                if(bitmap.getWidth()>maxSide||bitmap.getHeight()>maxSide){
                    Bitmap scaled=Bitmap.createScaledBitmap(bitmap,maxSide,maxSide,true);
                    if(scaled!=bitmap){bitmap.recycle();bitmap=scaled;}
                }
            }else if(Math.max(bitmap.getWidth(),bitmap.getHeight())>maxSide){
                float scale=(float)maxSide/Math.max(bitmap.getWidth(),bitmap.getHeight());
                int nw=Math.max(1,Math.round(bitmap.getWidth()*scale));
                int nh=Math.max(1,Math.round(bitmap.getHeight()*scale));
                Bitmap scaled=Bitmap.createScaledBitmap(bitmap,nw,nh,true);
                if(scaled!=bitmap){bitmap.recycle();bitmap=scaled;}
            }
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            int quality=85;
            do{out.reset();bitmap.compress(Bitmap.CompressFormat.JPEG,quality,out);quality-=12;}while(out.size()>maxBytes&&quality>=25);
            byte[] bytes=out.toByteArray();
            if(bytes.length>maxBytes)throw new IOException("Imagem muito grande");
            return bytes;
        }finally{
            bitmap.recycle();
        }
    }
    void uploadAvatarFromUri(Uri uri,File tempCamFile){
        String session=Api.token(this);
        if(!logged||session.isEmpty()){if(tempCamFile!=null)tempCamFile.delete();return;}
        Toast.makeText(this,"Atualizando foto de perfil…",Toast.LENGTH_SHORT).show();
        mediaIo.execute(()->{
            try{
                byte[] bytes=prepareImageBytes(uri,ChatPresentation.AVATAR_MAX_DIMENSION,true,ChatPresentation.AVATAR_MAX_BYTES);
                JSONObject res=Api.callSession(this,"/v1/avatar",Api.obj("data",Base64.encodeToString(bytes,Base64.NO_WRAP)),session);
                long ts=res.optLong("avatar_updated",0);
                long uid=Api.prefs(this).getLong("uid",0);
                Bitmap decoded=BitmapFactory.decodeByteArray(bytes,0,bytes.length);
                runOnUiThread(()->{
                    if(!logged||!session.equals(Api.token(this))){if(decoded!=null)decoded.recycle();return;}
                    myAvatarUpdated=ts;
                    avatarVersions.put(uid,ts);
                    if(decoded!=null&&ts>0)avatarCache.put(uid+":"+uid+":"+ts,decoded);
                    refreshSettingsAvatar();
                    Toast.makeText(this,"Foto de perfil atualizada",Toast.LENGTH_SHORT).show();
                });
            }catch(Exception e){
                runOnUiThread(()->{if(session.equals(Api.token(this)))error(e);});
            }finally{
                if(tempCamFile!=null)tempCamFile.delete();
            }
        });
    }
    void confirmRemoveAvatar(){
        if(!logged||myAvatarUpdated<=0)return;
        String session=Api.token(this);
        showTracked(new AlertDialog.Builder(this).setTitle("Remover foto de perfil?").setMessage("Suas iniciais voltarão a ser exibidas para a família.").setNegativeButton("Cancelar",null).setPositiveButton("Remover",(d,w)->io.execute(()->{
            try{
                Api.callSession(this,"/v1/avatar",Api.obj("data",""),session);
                long uid=Api.prefs(this).getLong("uid",0);
                runOnUiThread(()->{
                    if(!logged||!session.equals(Api.token(this)))return;
                    myAvatarUpdated=0;
                    avatarVersions.put(uid,0L);
                    refreshSettingsAvatar();
                    Toast.makeText(this,"Foto de perfil removida",Toast.LENGTH_SHORT).show();
                });
            }catch(Exception e){runOnUiThread(()->{if(session.equals(Api.token(this)))error(e);});}
        })).create());
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==22){
            savingImage=false;
            byte[] bytes=pendingSaveBytes;pendingSaveBytes=null;
            if(result!=RESULT_OK||data==null||data.getData()==null||bytes==null)return;
            Uri destUri=data.getData();
            mediaIo.execute(()->{try{
                try(OutputStream out=getContentResolver().openOutputStream(destUri)){
                    if(out==null)throw new IOException("Não foi possível salvar a foto");
                    out.write(bytes);
                }
                runOnUiThread(()->Toast.makeText(this,"Foto salva",Toast.LENGTH_SHORT).show());
            }catch(Exception e){runOnUiThread(()->error(e));}});
            return;
        }
        if(request==24||request==25){
            choosingImage=false;
            File cam=request==25?pendingCameraFile:null;
            if(request==25)pendingCameraFile=null;
            if(result!=RESULT_OK||!logged){if(cam!=null)cam.delete();return;}
            Uri uri=request==25?(cam!=null&&cam.length()>0?Uri.fromFile(cam):null):(data!=null?data.getData():null);
            if(uri==null){if(cam!=null)cam.delete();return;}
            uploadAvatarFromUri(uri,cam);
            return;
        }
        if(request==20||request==23){
            choosingImage=false;
            File cam=request==23?pendingCameraFile:null;
            if(request==23)pendingCameraFile=null;
            if(result!=RESULT_OK||!logged||listing||target!=mediaTarget||!mediaSession.equals(Api.token(this))){if(cam!=null)cam.delete();return;}
            Uri uri=request==23?(cam!=null&&cam.length()>0?Uri.fromFile(cam):null):(data!=null?data.getData():null);
            if(uri==null){if(cam!=null)cam.delete();return;}
            long dest=mediaTarget,parent=mediaReply;boolean flag=mediaImportant;String session=mediaSession,draft=mediaDraft;
            busy=true;if(attachButton!=null)attachButton.setEnabled(false);
            mediaIo.execute(()->{try{
                byte[] bytes=prepareImageBytes(uri,1600,false,1048576);
                Bitmap preview=BitmapFactory.decodeByteArray(bytes,0,bytes.length);
                runOnUiThread(()->{enableComposer();if(!logged||listing||target!=dest||!session.equals(Api.token(this))){if(preview!=null)preview.recycle();return;}
                    ScrollView sc=new ScrollView(this);
                    LinearLayout panel=vertical();panel.setPadding(dp(16),dp(10),dp(16),dp(8));sc.addView(panel);
                    ImageView photo=new ImageView(this);photo.setImageBitmap(preview);photo.setAdjustViewBounds(true);photo.setMaxHeight(dp(300));photo.setContentDescription("Prévia da foto a enviar");
                    panel.addView(photo,new LinearLayout.LayoutParams(-1,-2));
                    EditText captionInput=field("Adicionar legenda (opcional)",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
                    captionInput.setSingleLine(false);
                    captionInput.setText(draft);
                    captionInput.setSelection(draft.length());
                    captionInput.setMaxLines(4);
                    captionInput.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(4000)});
                    LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,-2);cp.topMargin=dp(12);
                    panel.addView(captionInput,cp);
                    AlertDialog confirm=new AlertDialog.Builder(this).setTitle("Enviar foto").setView(sc).setNegativeButton("Cancelar",null).setPositiveButton("Enviar",(d,w)->sendMedia("image",bytes,captionInput.getText().toString().trim(),dest,parent,flag,UUID.randomUUID().toString(),session,draft)).create();
                    confirm.setOnDismissListener(d->{photo.setImageDrawable(null);if(preview!=null)preview.recycle();});showTracked(confirm);});
            }catch(Exception e){runOnUiThread(()->{enableComposer();if(session.equals(Api.token(this)))error(e);});}finally{if(cam!=null)cam.delete();}});
        }
    }
    void requestRecording(){
        if(busy||recorder!=null)return;captureMediaTarget();
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},21);return;}
        beginRecording();
    }
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] grants){
        super.onRequestPermissionsResult(request,permissions,grants);
        if(request==21&&grants.length>0&&grants[0]==PackageManager.PERMISSION_GRANTED&&logged){if(visible)beginRecording();else pendingRecord=true;}
    }
    void beginRecording(){
        if(busy||recorder!=null||!logged||listing||target!=mediaTarget||!mediaSession.equals(Api.token(this)))return;
        stopAudio();
        try{
            recording=File.createTempFile("voice-",".m4a",getCacheDir());
            recorder=new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioChannels(1);recorder.setAudioSamplingRate(22050);recorder.setAudioEncodingBitRate(32000);recorder.setMaxDuration(120000);recorder.setMaxFileSize(1000000);
            recorder.setOutputFile(recording.getAbsolutePath());
            recorder.setOnInfoListener((r,what,extra)->{if(what==MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED||what==MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED)finishRecording(true);});
            recorder.prepare();recorder.start();
            sendTypingState(mediaTarget,"recording",true);
            if(recordingTypingTask!=null)main.removeCallbacks(recordingTypingTask);
            recordingTypingTask=new Runnable(){public void run(){if(recorder!=null&&logged){sendTypingState(mediaTarget,"recording",true);main.postDelayed(this,ChatPresentation.TYPING_THROTTLE_MS);}}};
            main.postDelayed(recordingTypingTask,ChatPresentation.TYPING_THROTTLE_MS);
            Chronometer timer=new Chronometer(this);timer.setTextSize(24);timer.setGravity(Gravity.CENTER);timer.setPadding(0,dp(16),0,dp(16));timer.setBase(SystemClock.elapsedRealtime());timer.start();
            recordingDialog=new AlertDialog.Builder(this).setTitle("Gravando mensagem de voz").setView(timer).setNegativeButton("Cancelar",(d,w)->finishRecording(false)).setPositiveButton("Revisar",(d,w)->finishRecording(true)).setOnCancelListener(d->finishRecording(false)).create();
            showTracked(recordingDialog);
        }catch(Exception e){finishRecording(false);error(e);}
    }
    void finishRecording(boolean send){
        if(recordingTypingTask!=null){main.removeCallbacks(recordingTypingTask);recordingTypingTask=null;}
        sendTypingState(mediaTarget,"idle",true);
        MediaRecorder r=recorder;recorder=null;File file=recording;recording=null;
        if(r!=null){try{r.stop();}catch(Exception e){send=false;}finally{r.release();}}
        if(recordingDialog!=null){recordingDialog.dismiss();recordingDialog=null;}
        if(file==null)return;
        try{if(send&&logged&&mediaSession.equals(Api.token(this))&&file.length()>0&&file.length()<=1048576){byte[] bytes=java.nio.file.Files.readAllBytes(file.toPath());reviewVoice(bytes,mediaTarget,mediaReply,mediaImportant);}}
        catch(Exception e){error(e);}finally{file.delete();}
    }
    void reviewVoice(byte[] bytes,long dest,long parent,boolean flag){
        if(!visible||listing||target!=dest)return;
        final String session=Api.token(this);
        LinearLayout panel=vertical();panel.setPadding(dp(20),dp(12),dp(20),dp(12));
        Button play=button("Ouvir gravação"),stop=button("Parar");panel.addView(play);panel.addView(stop);
        play.setOnClickListener(v->{stopAudio();try{
            File file=File.createTempFile("preview-",".m4a",getCacheDir());
            playing=file;try(FileOutputStream out=new FileOutputStream(file)){out.write(bytes);}
            player=new MediaPlayer();player.setDataSource(file.getAbsolutePath());player.setOnCompletionListener(p->stopAudio());player.setOnErrorListener((p,w,e)->{stopAudio();return true;});player.setOnPreparedListener(p->{if(p==player)p.start();});player.prepareAsync();
        }catch(Exception e){stopAudio();error(e);}});
        stop.setOnClickListener(v->stopAudio());
        voicePreview=new AlertDialog.Builder(this).setTitle("Revisar mensagem de voz").setView(panel).setNegativeButton("Descartar",null).setPositiveButton("Enviar",(d,w)->{if(session.equals(Api.token(this)))sendMedia("audio",bytes,dest,parent,flag);}).create();
        voicePreview.setOnDismissListener(d->{voicePreview=null;stopAudio();});showTracked(voicePreview);
    }
    void sendMedia(String kind,byte[] bytes,long dest,long parent,boolean flag){
        sendMedia(kind,bytes,"",dest,parent,flag,UUID.randomUUID().toString(),Api.token(this),"");
    }
    void sendMedia(String kind,byte[] bytes,String caption,long dest,long parent,boolean flag,String id,String token,String capturedDraft){
        if(busy||!logged||listing||target!=dest||token.isEmpty()||!token.equals(Api.token(this)))return;busy=true;attachButton.setEnabled(false);micButton.setEnabled(false);sendButton.setEnabled(false);
        long uid=Api.prefs(this).getLong("uid",0);
        String cleanCaption=caption==null?"":caption.trim();
        queueIo.execute(()->{try{
            if(!token.equals(Api.token(this)))throw new IOException("Sessão alterada");
            JSONObject payload;
            if("image".equals(kind)){
                payload=Api.obj("target",dest,"body","","caption",cleanCaption,"important",flag,"client_id",id,"reply",parent==0?JSONObject.NULL:parent,"media_kind",kind,"media",Base64.encodeToString(bytes,Base64.NO_WRAP));
            }else{
                payload=Api.obj("target",dest,"body","🎤 Mensagem de voz","important",flag,"client_id",id,"reply",parent==0?JSONObject.NULL:parent,"media_kind",kind,"media",Base64.encodeToString(bytes,Base64.NO_WRAP));
            }
            Outbox.enqueue(this,uid,payload);
            runOnUiThread(()->{enableComposer();if(!token.equals(Api.token(this)))return;stopTypingSilently();Outbox.kick(this);if(logged&&!listing&&target==dest){if("image".equals(kind)&&input!=null&&capturedDraft!=null&&!capturedDraft.isEmpty()&&input.getText().toString().trim().equals(capturedDraft))input.setText("");important.setChecked(alwaysReply());clearReplyTarget();forceScrollToBottom=true;unseenTailCount=0;load();}Toast.makeText(this,"Mídia na fila de envio",Toast.LENGTH_SHORT).show();});
        }catch(Exception e){runOnUiThread(()->{enableComposer();if(logged&&token.equals(Api.token(this)))new AlertDialog.Builder(this).setTitle("Não foi possível enviar").setMessage(e.getMessage()).setNegativeButton("Descartar",null).setPositiveButton("Tentar novamente",(d,w)->sendMedia(kind,bytes,cleanCaption,dest,parent,flag,id,token,capturedDraft)).show();});}});
    }
    void enableComposer(){busy=false;if(attachButton!=null){attachButton.setEnabled(true);micButton.setEnabled(true);sendButton.setEnabled(true);}}
    byte[] fetchMedia(long id,String session) throws Exception{
        JSONObject res=Api.callSession(this,"/v1/media",Api.obj("id",id),session);
        byte[] raw=Base64.decode(res.getString("data"),Base64.DEFAULT);
        return E2eeStore.decryptMediaResponse(this,res,raw);
    }
    void imageBubble(LinearLayout bubble,long id,String body){
        String key=Api.prefs(this).getLong("uid",0)+":"+id;Bitmap cached=imageCache.get(key);
        String cap=ChatPresentation.imageCaption(body);
        ImageView image=new ImageView(this);image.setAdjustViewBounds(true);image.setMaxWidth(dp(256));image.setMaxHeight(dp(270));image.setBackground(rounded(CHAT_BG,16));image.setClipToOutline(true);image.setContentDescription(cap.isEmpty()?"Imagem recebida":cap);
        if(cached!=null){image.setImageBitmap(cached);LinearLayout.LayoutParams ilp=new LinearLayout.LayoutParams(-2,-2);ilp.topMargin=dp(4);bubble.addView(image,ilp);image.setOnClickListener(v->showImage(id,cached,cap));}
        else{
            Button open=button("📷 Ver imagem");LinearLayout.LayoutParams olp=new LinearLayout.LayoutParams(-2,-2);olp.topMargin=dp(6);bubble.addView(open,olp);
            open.setOnClickListener(v->{if(loadingImages.contains(key))return;loadingImages.add(key);open.setEnabled(false);String token=Api.token(this);long dest=target;
                mediaIo.execute(()->{try{byte[] bytes=fetchMedia(id,token);BitmapFactory.Options o=new BitmapFactory.Options();o.inJustDecodeBounds=true;BitmapFactory.decodeByteArray(bytes,0,bytes.length,o);if(o.outWidth<=0||o.outHeight<=0)throw new IOException("Imagem inválida");o.inSampleSize=1;while(Math.max(o.outWidth,o.outHeight)/o.inSampleSize>1600)o.inSampleSize*=2;o.inJustDecodeBounds=false;Bitmap bmp=BitmapFactory.decodeByteArray(bytes,0,bytes.length,o);if(bmp==null)throw new IOException("Imagem inválida");
                    runOnUiThread(()->{loadingImages.remove(key);open.setEnabled(true);if(!logged||listing||!visible||target!=dest||!token.equals(Api.token(this))){bmp.recycle();return;}imageCache.put(key,bmp);lastJson="";load();showImage(id,bmp,cap);});
                }catch(Exception e){runOnUiThread(()->{loadingImages.remove(key);open.setEnabled(true);error(e);});}});});
        }
        if(!cap.isEmpty()){
            TextView capView=text(cap,15);capView.setMaxWidth(bubbleMaxWidth()-dp(28));capView.setLineSpacing(0,1.16f);capView.setPadding(0,dp(8),0,dp(2));
            highlightSearch(capView,cap);
            bubble.addView(capView);
        }
    }
    void showImage(long mid,Bitmap bmp,String caption){
        Dialog dialog=new Dialog(this,android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        LinearLayout container=vertical();container.setBackgroundColor(0xff070e12);
        if(dialog.getWindow()!=null&&Build.VERSION.SDK_INT>=30){
            dialog.getWindow().setDecorFitsSystemWindows(false);
            container.setOnApplyWindowInsetsListener((v,insets)->{
                android.graphics.Insets bars=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                v.setPadding(bars.left,bars.top,bars.right,bars.bottom);
                return insets;
            });
        }
        LinearLayout bar=new LinearLayout(this);bar.setGravity(Gravity.CENTER_VERTICAL);bar.setBackgroundColor(0xee101b20);bar.setPadding(dp(8),dp(6),dp(8),dp(6));
        Button zoomOut=iconButton("−","Diminuir zoom",SURFACE);
        TextView zoomLabel=text("1x",14);zoomLabel.setGravity(Gravity.CENTER);zoomLabel.setPadding(dp(8),0,dp(8),0);zoomLabel.setTypeface(null,Typeface.BOLD);
        Button zoomIn=iconButton("+","Aumentar zoom",SURFACE);
        Button save=button("Salvar");save.setContentDescription("Salvar foto na galeria");save.setMinimumHeight(dp(48));save.setMinHeight(dp(48));save.setBackground(rounded(ACTION,12));save.setTextColor(Color.WHITE);
        Button close=iconButton("×","Fechar foto",SURFACE);
        bar.addView(zoomOut,new LinearLayout.LayoutParams(dp(48),dp(48)));
        bar.addView(zoomLabel,new LinearLayout.LayoutParams(-2,dp(48)));
        bar.addView(zoomIn,new LinearLayout.LayoutParams(dp(48),dp(48)));
        View spacer=new View(this);bar.addView(spacer,new LinearLayout.LayoutParams(0,dp(1),1));
        LinearLayout.LayoutParams saveLp=new LinearLayout.LayoutParams(-2,dp(48));saveLp.rightMargin=dp(8);bar.addView(save,saveLp);
        bar.addView(close,new LinearLayout.LayoutParams(dp(48),dp(48)));
        container.addView(bar,new LinearLayout.LayoutParams(-1,-2));
        ZoomImageView zoomView=new ZoomImageView(this);
        zoomView.setContentDescription(caption!=null&&!caption.isEmpty()?caption:"Imagem da conversa");
        zoomView.setOnZoomChanged(()->zoomLabel.setText(zoomView.currentZoomLabel()));
        zoomView.setImageBitmap(bmp);
        container.addView(zoomView,new LinearLayout.LayoutParams(-1,0,1));
        if(caption!=null&&!caption.isEmpty()){
            ScrollView capScroll=new ScrollView(this);capScroll.setBackgroundColor(0xee101b20);
            TextView capView=text(caption,15);capView.setPadding(dp(16),dp(12),dp(16),dp(12));capScroll.addView(capView);
            container.addView(capScroll,new LinearLayout.LayoutParams(-1,-2));
        }
        zoomOut.setOnClickListener(v->zoomView.zoomOut());
        zoomIn.setOnClickListener(v->zoomView.zoomIn());
        save.setOnClickListener(v->saveImageToGallery(mid,bmp));
        close.setOnClickListener(v->dialog.dismiss());
        dialog.setContentView(container);
        showTracked(dialog);
    }
    void saveImageToGallery(long mid,Bitmap bmp){
        if(bmp==null||bmp.isRecycled()){Toast.makeText(this,"Imagem indisponível",Toast.LENGTH_SHORT).show();return;}
        String filename="FamilyChat_"+mid+".jpg";
        mediaIo.execute(()->{try{
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            if(!bmp.compress(Bitmap.CompressFormat.JPEG,95,out))throw new IOException("Falha ao preparar foto");
            byte[] bytes=out.toByteArray();
            if(Build.VERSION.SDK_INT>=29){
                ContentValues values=new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME,filename);
                values.put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg");
                values.put(MediaStore.Images.Media.RELATIVE_PATH,Environment.DIRECTORY_PICTURES+"/FamilyChat");
                values.put(MediaStore.Images.Media.IS_PENDING,1);
                Uri uri=getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);
                if(uri==null)throw new IOException("Não foi possível criar arquivo na galeria");
                try{
                    try(OutputStream os=getContentResolver().openOutputStream(uri)){
                        if(os==null)throw new IOException("Não foi possível gravar na galeria");
                        os.write(bytes);
                    }
                    values.clear();
                    values.put(MediaStore.Images.Media.IS_PENDING,0);
                    getContentResolver().update(uri,values,null,null);
                }catch(Exception ex){
                    getContentResolver().delete(uri,null,null);
                    throw ex;
                }
                runOnUiThread(()->Toast.makeText(this,"Foto salva na galeria",Toast.LENGTH_SHORT).show());
            }else{
                runOnUiThread(()->{
                    if(isFinishing())return;
                    pendingSaveBytes=bytes;savingImage=true;
                    Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("image/jpeg");
                    intent.putExtra(Intent.EXTRA_TITLE,filename);
                    try{startActivityForResult(intent,22);}catch(ActivityNotFoundException ex){savingImage=false;pendingSaveBytes=null;error(ex);}
                });
            }
        }catch(Exception e){runOnUiThread(()->error(e));}});
    }
    void audioBubble(LinearLayout bubble,long mid){
        LinearLayout voice=new LinearLayout(this);voice.setGravity(Gravity.CENTER_VERTICAL);voice.setMinimumWidth(dp(244));voice.setPadding(0,dp(4),0,dp(4));
        Button play=iconButton("▶","Reproduzir áudio",ACTION);play.setTextSize(17);
        LinearLayout center=vertical();center.setPadding(dp(10),0,dp(10),0);
        SeekBar seek=new SeekBar(this);
        seek.setProgressTintList(ColorStateList.valueOf(ACCENT));
        seek.setThumbTintList(ColorStateList.valueOf(ACCENT));
        seek.setContentDescription("Posição do áudio");
        seek.setMax(1000);
        TextView time=text("Mensagem de voz",11);time.setTextColor(MUTED);time.setPadding(dp(4),0,0,0);
        center.addView(seek,new LinearLayout.LayoutParams(-1,dp(36)));
        center.addView(time,new LinearLayout.LayoutParams(-1,-2));
        Button speed=button(ChatPresentation.speedLabel(audioSpeedIndex));
        speed.setContentDescription("Velocidade de reprodução");
        speed.setTextSize(12);speed.setTextColor(INK);speed.setMinWidth(dp(44));speed.setMinimumWidth(dp(44));speed.setMinHeight(dp(36));speed.setMinimumHeight(dp(36));speed.setPadding(dp(10),0,dp(10),0);speed.setBackground(rippleStroke(SURFACE_ALT,BORDER,16));
        voice.addView(play,new LinearLayout.LayoutParams(dp(42),dp(42)));
        voice.addView(center,new LinearLayout.LayoutParams(0,-2,1));
        voice.addView(speed,new LinearLayout.LayoutParams(-2,dp(36)));
        bubble.addView(voice,new LinearLayout.LayoutParams(-1,-2));
        AudioRowViews row=new AudioRowViews();row.play=play;row.seek=seek;row.time=time;row.speed=speed;
        audioRowViews.put(mid,row);
        play.setOnClickListener(v->toggleAudio(mid));
        speed.setOnClickListener(v->cycleAudioSpeed());
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar s,int progress,boolean fromUser){
                if(!fromUser||playingMid!=mid||!playerPrepared||playerDurationMs<=0)return;
                row.time.setText(ChatPresentation.formatDuration(progress)+" / "+ChatPresentation.formatDuration(playerDurationMs));
            }
            @Override public void onStartTrackingTouch(SeekBar s){
                if(playingMid==mid&&playerPrepared)userSeekingAudio=true;
            }
            @Override public void onStopTrackingTouch(SeekBar s){
                if(playingMid==mid&&player!=null&&playerPrepared){
                    try{player.seekTo(Math.max(0,Math.min(playerDurationMs,s.getProgress())));}catch(Exception ignored){}
                }
                userSeekingAudio=false;
                syncAudioRow(mid);
                if(deferredAudioRender){deferredAudioRender=false;lastJson="";load();}
            }
        });
        syncAudioRow(mid);
    }
    void syncAudioRow(long mid){
        AudioRowViews row=audioRowViews.get(mid);if(row==null)return;
        boolean active=playingMid==mid;
        boolean loading=loadingAudioMid==mid;
        row.speed.setText(ChatPresentation.speedLabel(audioSpeedIndex));
        Integer cachedDur=audioDurationsMs.get(mid);
        if(loading){
            row.play.setText("…");row.play.setContentDescription("Carregando áudio");
            row.seek.setEnabled(false);row.seek.setProgress(0);
            row.time.setText("Carregando áudio…");
        }else if(active&&player!=null&&playerPrepared){
            boolean playingNow=!playerPaused;
            row.play.setText(playingNow?"⏸":"▶");
            row.play.setContentDescription(playingNow?"Pausar áudio":"Reproduzir áudio");
            int dur=playerDurationMs>0?playerDurationMs:(cachedDur!=null?cachedDur:0);
            int pos=0;try{pos=Math.max(0,player.getCurrentPosition());}catch(Exception ignored){}
            row.seek.setEnabled(dur>0);
            if(dur>0&&!userSeekingAudio){row.seek.setMax(dur);row.seek.setProgress(Math.min(dur,pos));}
            row.time.setText(dur>0?ChatPresentation.formatDuration(pos)+" / "+ChatPresentation.formatDuration(dur):"Mensagem de voz");
        }else{
            row.play.setText("▶");row.play.setContentDescription("Reproduzir áudio");
            row.seek.setEnabled(false);row.seek.setMax(cachedDur!=null&&cachedDur>0?cachedDur:1000);row.seek.setProgress(0);
            row.time.setText(cachedDur!=null&&cachedDur>0?"00:00 / "+ChatPresentation.formatDuration(cachedDur):"Mensagem de voz");
        }
    }
    void syncAllAudioSpeeds(){
        String label=ChatPresentation.speedLabel(audioSpeedIndex);
        for(AudioRowViews row:audioRowViews.values())if(row.speed!=null)row.speed.setText(label);
    }
    void applyPlaybackSpeed(){
        if(player==null||!playerPrepared)return;
        try{
            if(player.isPlaying())player.setPlaybackParams(player.getPlaybackParams().setSpeed(ChatPresentation.speedValue(audioSpeedIndex)));
        }catch(Exception ignored){}
    }
    void cycleAudioSpeed(){
        audioSpeedIndex=ChatPresentation.nextSpeedIndex(audioSpeedIndex);
        applyPlaybackSpeed();
        syncAllAudioSpeeds();
    }
    void toggleAudio(long id){
        if(loadingAudioMid==id)return;
        if(playingMid==id&&player!=null&&playerPrepared){
            try{
                if(playerPaused){
                    player.start();playerPaused=false;applyPlaybackSpeed();
                    main.removeCallbacks(audioProgressTick);main.post(audioProgressTick);
                }else{
                    player.pause();playerPaused=true;main.removeCallbacks(audioProgressTick);
                }
            }catch(Exception e){stopAudio();error(e);}
            syncAudioRow(id);
            return;
        }
        stopAudio();
        long generation=playbackGeneration;long dest=target;String token=Api.token(this);
        loadingAudioMid=id;syncAudioRow(id);
        mediaIo.execute(()->{File file=null;try{
            byte[] bytes=fetchMedia(id,token);file=File.createTempFile("play-",".m4a",getCacheDir());try(FileOutputStream out=new FileOutputStream(file)){out.write(bytes);}File ready=file;
            runOnUiThread(()->{
                if(!logged||!visible||listing||target!=dest||generation!=playbackGeneration||!token.equals(Api.token(this))){
                    ready.delete();if(loadingAudioMid==id){loadingAudioMid=0;syncAudioRow(id);}return;
                }
                try{
                    loadingAudioMid=0;playing=ready;playingMid=id;playerPrepared=false;playerPaused=false;playerDurationMs=0;
                    player=new MediaPlayer();
                    player.setDataSource(ready.getAbsolutePath());
                    player.setOnCompletionListener(p->{if(p==player)stopAudio();});
                    player.setOnErrorListener((p,w,e)->{if(p==player){stopAudio();Toast.makeText(this,"Não foi possível reproduzir o áudio",Toast.LENGTH_SHORT).show();}return true;});
                    player.setOnPreparedListener(p->{
                        if(p!=player)return;
                        playerPrepared=true;playerPaused=false;
                        playerDurationMs=Math.max(0,p.getDuration());
                        if(playerDurationMs>0)audioDurationsMs.put(id,playerDurationMs);
                        p.start();applyPlaybackSpeed();
                        syncAudioRow(id);
                        main.removeCallbacks(audioProgressTick);main.post(audioProgressTick);
                    });
                    player.prepareAsync();
                    syncAudioRow(id);
                }catch(Exception e){stopAudio();error(e);}
            });
        }catch(Exception e){if(file!=null)file.delete();runOnUiThread(()->{if(loadingAudioMid==id){loadingAudioMid=0;syncAudioRow(id);}error(e);});}});
    }
    void stopAudio(){
        playbackGeneration++;
        main.removeCallbacks(audioProgressTick);
        long prevPlaying=playingMid,prevLoading=loadingAudioMid;
        playingMid=0;loadingAudioMid=0;playerPrepared=false;playerPaused=false;playerDurationMs=0;userSeekingAudio=false;
        if(player!=null){try{player.release();}catch(Exception ignored){}player=null;}
        if(playing!=null){playing.delete();playing=null;}
        if(prevPlaying>0)syncAudioRow(prevPlaying);
        if(prevLoading>0&&prevLoading!=prevPlaying)syncAudioRow(prevLoading);
    }
    void send(Button b){if(busy)return;String body=input.getText().toString().trim();if(body.isEmpty())return;if(body.length()>4000){Toast.makeText(this,"Limite de 4000 caracteres",Toast.LENGTH_SHORT).show();return;}boolean flag=important.isChecked();long dest=target,parent=reply,uid=Api.prefs(this).getLong("uid",0);String id=UUID.randomUUID().toString(),session=Api.token(this);busy=true;b.setEnabled(false);
        queueIo.execute(()->{try{if(!session.equals(Api.token(this)))throw new IOException("Sessão alterada");Outbox.enqueue(this,uid,Api.obj("target",dest,"body",body,"important",flag,"client_id",id,"reply",parent==0?JSONObject.NULL:parent));runOnUiThread(()->{busy=false;b.setEnabled(true);if(!session.equals(Api.token(this)))return;stopTypingSilently();Outbox.kick(this);if(logged&&!listing&&target==dest){if(input.getText().toString().trim().equals(body))input.setText("");important.setChecked(alwaysReply());clearReplyTarget();forceScrollToBottom=true;unseenTailCount=0;load();}Toast.makeText(this,"Mensagem na fila de envio",Toast.LENGTH_SHORT).show();});}
        catch(Exception e){runOnUiThread(()->{busy=false;b.setEnabled(true);error(e);});}});}
    JSONArray historySnapshot=new JSONArray();
    void ackBatch(JSONArray batch,long uid,String session){
        if(!visible||batch==null||batch.length()==0)return;
        JSONArray read=new JSONArray();
        for(int i=0;i<batch.length();i++){
            JSONObject m=batch.optJSONObject(i);
            if(m==null)continue;
            if(m.optLong("sender")!=uid&&!m.optBoolean("deleted",false))read.put(m.optLong("id"));
        }
        if(read.length()==0)return;
        io.execute(()->{try{if(session.equals(Api.token(this)))Api.callSession(this,"/v1/ack",Api.obj("ids",read,"seen",true),session);}catch(Exception ignored){}});
    }
    JSONArray mergeHistoryWindow(JSONArray existing,JSONArray latest){
        if(existing==null||existing.length()==0||latest==null||latest.length()==0)return latest==null?new JSONArray():latest;
        long existingFirst=existing.optJSONObject(0)!=null?existing.optJSONObject(0).optLong("id",Long.MAX_VALUE):Long.MAX_VALUE;
        long latestFirst=latest.optJSONObject(0)!=null?latest.optJSONObject(0).optLong("id",0):0;
        if(existingFirst>=latestFirst)return latest;
        java.util.ArrayList<JSONObject> combined=new java.util.ArrayList<>();
        for(int i=0;i<existing.length();i++){
            JSONObject m=existing.optJSONObject(i);
            if(m!=null&&m.optLong("id",0)<latestFirst)combined.add(m);
        }
        for(int i=0;i<latest.length();i++){
            JSONObject m=latest.optJSONObject(i);
            if(m!=null)combined.add(m);
        }
        int start=ChatPresentation.mergeWindowStart(combined.size(),ChatPresentation.MAX_HISTORY_MESSAGES);
        JSONArray out=new JSONArray();
        for(int i=start;i<combined.size();i++)out.put(combined.get(i));
        return out;
    }
    JSONArray prependHistoryWindow(JSONArray older,JSONArray existing){
        java.util.HashSet<Long> seenIds=new java.util.HashSet<>();
        java.util.ArrayList<JSONObject> combined=new java.util.ArrayList<>();
        if(older!=null)for(int i=0;i<older.length();i++){
            JSONObject m=older.optJSONObject(i);
            if(m!=null&&seenIds.add(m.optLong("id",0)))combined.add(m);
        }
        if(existing!=null)for(int i=0;i<existing.length();i++){
            JSONObject m=existing.optJSONObject(i);
            if(m!=null&&seenIds.add(m.optLong("id",0)))combined.add(m);
        }
        int start=ChatPresentation.mergeWindowStart(combined.size(),ChatPresentation.MAX_HISTORY_MESSAGES);
        JSONArray out=new JSONArray();
        for(int i=start;i<combined.size();i++)out.put(combined.get(i));
        return out;
    }
    void loadOlderMessages(){
        if(!logged||listing||loadingOlder||!hasMoreOlder||historyAnchor!=0||messages==null||scroll==null||historySnapshot.length()==0||historySnapshot.length()>=ChatPresentation.MAX_HISTORY_MESSAGES)return;
        JSONObject first=historySnapshot.optJSONObject(0);
        long oldestId=first!=null?first.optLong("id",0):0;
        if(oldestId<=1)return;
        loadingOlder=true;lastJson="";
        long dest=target,uid=Api.prefs(this).getLong("uid",0);String session=Api.token(this);ScrollView current=scroll;
        render(historySnapshot,dest,new JSONArray(),true);
        io.execute(()->{
            JSONArray queued;
            try{queued=Outbox.list(this,uid,dest);}catch(Exception ex){queued=new JSONArray();}
            final JSONArray pending=queued;
            try{
                JSONObject res=Api.callSession(this,"/v1/history",Api.obj("target",dest,"before",oldestId),session);
                JSONArray older=res.getJSONArray("messages");
                E2eeStore.decryptArrayInPlace(this,older);
                boolean more=res.optBoolean("has_more",false);
                runOnUiThread(()->{
                    loadingOlder=false;
                    if(!logged||listing||scroll!=current||target!=dest||historyAnchor!=0||!session.equals(Api.token(this)))return;
                    prependOldHeight=messages.getHeight();
                    prependOldY=scroll.getScrollY();
                    preservePrependScroll=true;
                    historySnapshot=prependHistoryWindow(older,historySnapshot);
                    hasMoreOlder=more&&historySnapshot.length()<ChatPresentation.MAX_HISTORY_MESSAGES;
                    lastJson="";
                    render(historySnapshot,dest,pending,true);
                    ackBatch(older,uid,session);
                });
            }catch(Exception e){
                runOnUiThread(()->{
                    loadingOlder=false;
                    if(!logged||listing||scroll!=current||target!=dest||!session.equals(Api.token(this)))return;
                    lastJson="";render(historySnapshot,dest,pending,true);
                    if(e instanceof Api.Failure&&((Api.Failure)e).status==401)endLocalSession();else error(e);
                });
            }
        });
    }
    void jumpToMessage(long replyId){
        if(replyId<=0||!logged||listing)return;
        View rowView=rowViewsByMid.get(replyId);
        if(rowView!=null&&scroll!=null&&messages!=null&&rowView.getParent()==messages){
            scroll.smoothScrollTo(0,Math.max(0,rowView.getTop()-Math.max(dp(12),(scroll.getHeight()-rowView.getHeight())/2)));
            if(clearFlashHighlight!=null)main.removeCallbacks(clearFlashHighlight);
            if(flashHighlightMid>0&&flashHighlightMid!=replyId){
                View prev=bubbleViewsByMid.get(flashHighlightMid);
                if(prev!=null&&prev.getBackground() instanceof GradientDrawable){
                    GradientDrawable pg=(GradientDrawable)prev.getBackground();
                    pg.setStroke(flashHighlightMid==historyAnchor?dp(2):0,ACCENT);
                }
            }
            flashHighlightMid=replyId;
            View targetBubble=bubbleViewsByMid.get(replyId);
            if(targetBubble!=null&&targetBubble.getBackground() instanceof GradientDrawable){
                ((GradientDrawable)targetBubble.getBackground()).setStroke(dp(2),0xffffd54f);
            }
            clearFlashHighlight=()->{
                long oldId=flashHighlightMid;flashHighlightMid=0;clearFlashHighlight=null;
                View v=bubbleViewsByMid.get(oldId);
                if(v!=null&&v.getBackground() instanceof GradientDrawable){
                    ((GradientDrawable)v.getBackground()).setStroke(oldId==historyAnchor?dp(2):0,ACCENT);
                }
            };
            main.postDelayed(clearFlashHighlight,1600);
            return;
        }
        openSearchResult(replyId);
    }
    void toggleReaction(long mid,String emoji){
        if(!logged||listing||!ChatPresentation.isReactionAllowed(emoji))return;
        long dest=target;String session=Api.token(this);
        io.execute(()->{try{
            JSONObject res=Api.callSession(this,"/v1/react",Api.obj("id",mid,"emoji",emoji),session);
            JSONArray rx=res.optJSONArray("reactions");
            runOnUiThread(()->{
                if(!logged||listing||target!=dest||!session.equals(Api.token(this)))return;
                for(int i=0;i<historySnapshot.length();i++){
                    JSONObject row=historySnapshot.optJSONObject(i);
                    if(row!=null&&row.optLong("id")==mid){try{row.put("reactions",rx==null?new JSONArray():rx);}catch(Exception ignored){}break;}
                }
                lastJson="";load();
            });
        }catch(Exception e){runOnUiThread(()->{if(e instanceof Api.Failure&&((Api.Failure)e).status==401)endLocalSession();else error(e);});}});
    }
    void confirmDeleteMessage(long mid){
        if(!logged||listing)return;
        String session=Api.token(this);long dest=target;long uid=Api.prefs(this).getLong("uid",0);
        showTracked(new AlertDialog.Builder(this).setTitle("Apagar mensagem?").setMessage("A mensagem será apagada para todos na conversa.").setNegativeButton("Cancelar",null).setPositiveButton("Apagar",(d,w)->io.execute(()->{try{
            Api.callSession(this,"/v1/delete",Api.obj("id",mid),session);
            runOnUiThread(()->{
                if(!logged||listing||target!=dest||!session.equals(Api.token(this)))return;
                if(playingMid==mid||loadingAudioMid==mid)stopAudio();
                imageCache.remove(uid+":"+mid);
                if(reply==mid)clearReplyTarget();
                if(currentPinned!=null&&currentPinned.optLong("id",0)==mid){currentPinned=null;updatePinnedBanner();}
                for(int i=0;i<historySnapshot.length();i++){
                    JSONObject row=historySnapshot.optJSONObject(i);
                    if(row!=null&&row.optLong("id")==mid){
                        try{row.put("deleted",true);row.put("body","Mensagem apagada");row.put("important",0);row.put("media_kind",JSONObject.NULL);row.put("reactions",new JSONArray());row.put("edited_at",JSONObject.NULL);row.put("forwarded",false);}catch(Exception ignored){}
                        break;
                    }
                }
                lastJson="";load();
            });
        }catch(Exception e){runOnUiThread(()->{if(e instanceof Api.Failure&&((Api.Failure)e).status==401)endLocalSession();else error(e);});}})).create());
    }
    void showEditMessageDialog(JSONObject m){
        if(m==null||!logged||listing)return;
        long mid=m.optLong("id",0);if(mid<=0)return;
        long dest=target;long uid=Api.prefs(this).getLong("uid",0);String session=Api.token(this);
        String mediaKind=m.optString("media_kind","");
        boolean isImage="image".equals(mediaKind);
        String initial=ChatPresentation.editableText(mediaKind,m.optString("body",""));
        LinearLayout panel=vertical();panel.setPadding(dp(16),dp(8),dp(16),dp(8));
        if(isImage){
            TextView hint=text("Deixe em branco para remover a legenda da foto.",13);hint.setTextColor(MUTED);hint.setPadding(0,0,0,dp(6));panel.addView(hint);
        }
        EditText edit=field(isImage?"Legenda (opcional)":"Mensagem",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        edit.setSingleLine(false);
        edit.setText(initial);edit.setSelection(initial.length());
        edit.setMaxLines(5);
        edit.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(4000)});
        panel.addView(edit,new LinearLayout.LayoutParams(-1,-2));
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(isImage?"Editar legenda":"Editar mensagem").setView(panel).setNegativeButton("Cancelar",null).setPositiveButton("Salvar",null).create();
        dialog.setOnShowListener(d->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String textVal=edit.getText().toString().trim();
            if(!isImage&&textVal.isEmpty()){edit.setError("A mensagem não pode ficar vazia");return;}
            v.setEnabled(false);
            io.execute(()->{try{
                JSONObject reqBody;
                boolean isE2eeEdit=m.optBoolean("e2ee_active",false);
                if(isE2eeEdit){
                    JSONObject kd=Api.callSession(this,"/v1/keys?target="+m.optLong("target"),null,session);
                    JSONArray unenc=kd.optJSONArray("unencrypted_members");
                    java.util.List<E2eeCrypto.RecipientDevice> devs=E2eeStore.parseDevices(kd);
                    if((unenc!=null&&unenc.length()>0)||devs.isEmpty())throw new IOException("Não foi possível recifrar a mensagem E2EE.");
                    E2eeCrypto.EncryptedMessage enc=E2eeCrypto.encryptMessage(m.optLong("sender"),m.optLong("target"),m.optString("client_id",""),mediaKind.isEmpty()?null:mediaKind,textVal,null,devs);
                    reqBody=Api.obj("id",mid,"body",enc.body,"e2ee",E2eeStore.toWireE2ee(enc));
                }else{
                    reqBody=Api.obj("id",mid,"body",textVal);
                }
                JSONObject res=Api.callSession(this,"/v1/edit",reqBody,session);
                runOnUiThread(()->{
                    dialog.dismiss();
                    if(!logged||listing||target!=dest||!session.equals(Api.token(this)))return;
                    String newBody=isE2eeEdit?(isImage&&textVal.isEmpty()?"📷 Imagem":textVal):res.optString("body",textVal);
                    Object newEdited=res.isNull("edited_at")?JSONObject.NULL:res.optLong("edited_at");
                    for(int i=0;i<historySnapshot.length();i++){
                        JSONObject row=historySnapshot.optJSONObject(i);
                        if(row!=null&&row.optLong("id")==mid){
                            try{row.put("body",newBody);row.put("edited_at",newEdited);}catch(Exception ignored){}
                            if(reply==mid&&!replyFromGroup)setReplyFromMessage(row,uid,false);
                            break;
                        }
                    }
                    if(currentPinned!=null&&currentPinned.optLong("id",0)==mid){
                        try{
                            currentPinned.put("body",newBody);
                            currentPinned.put("preview",ChatPresentation.replySnippet(currentPinned.optString("media_kind",""),newBody));
                            currentPinned.put("edited_at",newEdited);
                        }catch(Exception ignored){}
                        updatePinnedBanner();
                    }
                    lastJson="";load();
                });
            }catch(Exception e){runOnUiThread(()->{v.setEnabled(true);if(e instanceof Api.Failure&&((Api.Failure)e).status==401)endLocalSession();else error(e);});}});
        }));
        showTracked(dialog);
    }
    void showForwardDialog(JSONObject m){
        if(m==null||!logged||listing)return;
        long mid=m.optLong("id",0);if(mid<=0)return;
        long currentTarget=target;String session=Api.token(this);
        io.execute(()->{try{
            JSONArray peopleArr=Api.callSession(this,"/v1/people",null,session).getJSONArray("people");
            runOnUiThread(()->{
                if(!logged||listing||!session.equals(Api.token(this)))return;
                ScrollView sc=new ScrollView(this);
                LinearLayout panel=vertical();panel.setPadding(dp(16),dp(8),dp(16),dp(12));sc.addView(panel);
                String preview=ChatPresentation.replySnippet(m.optString("media_kind",""),m.optString("body",""));
                TextView prevView=text(preview,13);prevView.setTextColor(MUTED);prevView.setMaxLines(2);prevView.setEllipsize(android.text.TextUtils.TruncateAt.END);prevView.setPadding(0,0,0,dp(10));panel.addView(prevView);
                final AlertDialog[] dlg=new AlertDialog[1];
                java.util.ArrayList<long[]> targets=new java.util.ArrayList<>();
                java.util.ArrayList<String> names=new java.util.ArrayList<>();
                targets.add(new long[]{0L});names.add("Família");
                for(int i=0;i<peopleArr.length();i++){
                    JSONObject p=peopleArr.optJSONObject(i);if(p==null)continue;
                    targets.add(new long[]{p.optLong("id")});names.add(p.optString("name",""));
                }
                for(int i=0;i<targets.size();i++){
                    long destId=targets.get(i)[0];String destName=names.get(i);
                    Button b=button(destName);b.setMinHeight(dp(48));b.setMinimumHeight(dp(48));
                    LinearLayout.LayoutParams blp=new LinearLayout.LayoutParams(-1,-2);blp.bottomMargin=dp(6);
                    panel.addView(b,blp);
                    b.setOnClickListener(v->{
                        if(dlg[0]!=null)dlg[0].dismiss();
                        String cid=UUID.randomUUID().toString();
                        io.execute(()->{try{
                            JSONObject req=Api.obj("source_id",mid,"target",destId,"client_id",cid);
                            boolean srcE2ee=m.optBoolean("e2ee_active",false);
                            long myUid=Api.prefs(this).getLong("uid",0);
                            if(srcE2ee||E2eeStore.isSupported(this)){
                                JSONObject kd=Api.callSession(this,"/v1/keys?target="+destId,null,session);
                                JSONArray unenc=kd.optJSONArray("unencrypted_members");
                                java.util.List<E2eeCrypto.RecipientDevice> devs=E2eeStore.parseDevices(kd);
                                long mySid=E2eeStore.currentSid(this);
                                boolean hasSelf=false;for(E2eeCrypto.RecipientDevice d:devs)if(d.sid==mySid){hasSelf=true;break;}
                                boolean canE2ee=(unenc==null||unenc.length()==0)&&hasSelf&&!devs.isEmpty();
                                if(srcE2ee&&!canE2ee)throw new IOException("Não é possível encaminhar mensagem E2EE para conversa com membro sem atualização.");
                                if(canE2ee){
                                    String mk=m.isNull("media_kind")?"":m.optString("media_kind","");
                                    byte[] mediaBytes=mk.isEmpty()?null:fetchMedia(mid,session);
                                    String plainText="image".equals(mk)?ChatPresentation.imageCaption(m.optString("body","")):"audio".equals(mk)?"":m.optString("body","");
                                    E2eeCrypto.EncryptedMessage enc=E2eeCrypto.encryptMessage(myUid,destId,cid,mk.isEmpty()?null:mk,plainText,mediaBytes,devs);
                                    req.put("body",enc.body);
                                    req.put("e2ee",E2eeStore.toWireE2ee(enc));
                                    if(enc.mediaEnvelope!=null)req.put("media",Base64.encodeToString(enc.mediaEnvelope,Base64.NO_WRAP));
                                }
                            }
                            Api.callSession(this,"/v1/forward",req,session);
                            runOnUiThread(()->{
                                if(!logged||!session.equals(Api.token(this)))return;
                                Toast.makeText(this,"Mensagem encaminhada para "+destName,Toast.LENGTH_SHORT).show();
                                if(!listing&&target==destId&&destId==currentTarget){lastJson="";load();}
                            });
                        }catch(Exception e){runOnUiThread(()->{if(e instanceof Api.Failure&&((Api.Failure)e).status==401)endLocalSession();else error(e);});}});
                    });
                }
                dlg[0]=new AlertDialog.Builder(this).setTitle("Encaminhar para").setView(sc).setNegativeButton("Cancelar",null).create();
                showTracked(dlg[0]);
            });
        }catch(Exception e){runOnUiThread(()->{if(e instanceof Api.Failure&&((Api.Failure)e).status==401)endLocalSession();else error(e);});}});
    }
    void pinMessage(long mid){
        if(!logged||listing||mid<=0)return;
        long dest=target;String session=Api.token(this);
        io.execute(()->{try{
            JSONObject res=Api.callSession(this,"/v1/pin",Api.obj("id",mid),session);
            JSONObject pinned=res.optJSONObject("pinned");
            E2eeStore.decryptPinnedInPlace(this,pinned);
            runOnUiThread(()->{
                if(!logged||listing||target!=dest||!session.equals(Api.token(this)))return;
                currentPinned=pinned;updatePinnedBanner();
                Toast.makeText(this,"Mensagem fixada no topo",Toast.LENGTH_SHORT).show();
            });
        }catch(Exception e){runOnUiThread(()->{if(e instanceof Api.Failure&&((Api.Failure)e).status==401)endLocalSession();else error(e);});}});
    }
    void confirmUnpinMessage(){
        if(!logged||listing||currentPinned==null)return;
        long dest=target;long pinnedId=currentPinned.optLong("id",0);String session=Api.token(this);
        showTracked(new AlertDialog.Builder(this).setTitle("Desafixar aviso?").setMessage("A mensagem continuará no histórico da conversa.").setNegativeButton("Cancelar",null).setPositiveButton("Desafixar",(d,w)->io.execute(()->{try{
            JSONObject res=Api.callSession(this,"/v1/unpin",Api.obj("target",dest,"id",pinnedId),session);
            JSONObject pinned=res.optJSONObject("pinned");
            E2eeStore.decryptPinnedInPlace(this,pinned);
            runOnUiThread(()->{
                if(!logged||listing||target!=dest||!session.equals(Api.token(this)))return;
                currentPinned=pinned;updatePinnedBanner();
            });
        }catch(Exception e){runOnUiThread(()->{if(e instanceof Api.Failure&&((Api.Failure)e).status==401)endLocalSession();else error(e);});}})).create());
    }
    void showMessageActions(JSONObject m){
        if(m==null||m.optBoolean("deleted",false)||!logged||listing)return;
        long uid=Api.prefs(this).getLong("uid",0);
        long mid=m.optLong("id");
        boolean own=m.optLong("sender")==uid;
        JSONArray reactions=m.optJSONArray("reactions");
        LinearLayout panel=vertical();panel.setPadding(dp(16),dp(10),dp(16),dp(8));
        HorizontalScrollView emojiScroll=new HorizontalScrollView(this);emojiScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout emojiRow=new LinearLayout(this);emojiRow.setGravity(Gravity.CENTER_VERTICAL);
        emojiScroll.addView(emojiRow);panel.addView(emojiScroll,new LinearLayout.LayoutParams(-1,-2));
        final AlertDialog[] holder=new AlertDialog[1];
        for(int i=0;i<ChatPresentation.REACTION_EMOJIS.length;i++){
            String emoji=ChatPresentation.REACTION_EMOJIS[i];
            String label=ChatPresentation.REACTION_LABELS[i];
            boolean mine=false;
            if(reactions!=null)for(int j=0;j<reactions.length();j++){
                JSONObject r=reactions.optJSONObject(j);
                if(r!=null&&emoji.equals(r.optString("emoji"))&&r.optBoolean("mine",false)){mine=true;break;}
            }
            Button eb=iconButton(emoji,label,mine?ACTION:SURFACE);
            eb.setTextSize(22);
            LinearLayout.LayoutParams elp=new LinearLayout.LayoutParams(dp(48),dp(48));
            if(i>0)elp.leftMargin=dp(6);
            emojiRow.addView(eb,elp);
            eb.setOnClickListener(v->{if(holder[0]!=null)holder[0].dismiss();toggleReaction(mid,emoji);});
        }
        if(reactions!=null&&reactions.length()>0){
            StringBuilder who=new StringBuilder();
            for(int j=0;j<reactions.length();j++){
                JSONObject r=reactions.optJSONObject(j);if(r==null)continue;
                JSONArray namesArr=r.optJSONArray("names");
                String[] names=new String[namesArr==null?0:namesArr.length()];
                for(int k=0;k<names.length;k++)names[k]=namesArr.optString(k,"");
                String line=ChatPresentation.formatReactionSummary(r.optString("emoji",""),names);
                if(!line.isEmpty()){if(who.length()>0)who.append(" · ");who.append(line);}
            }
            if(who.length()>0){
                TextView whoView=text(who.toString(),13);whoView.setTextColor(MUTED);whoView.setPadding(0,dp(10),0,dp(6));
                panel.addView(whoView);
            }
        }
        Button repBtn=primaryButton("Responder");LinearLayout.LayoutParams actGap=new LinearLayout.LayoutParams(-1,-2);actGap.topMargin=dp(12);panel.addView(repBtn,actGap);
        repBtn.setOnClickListener(v->{if(holder[0]!=null)holder[0].dismiss();setReplyFromMessage(m,uid);if(input!=null)input.requestFocus();});
        if(ChatPresentation.canReplyPrivately(target,own,false)){
            Button privBtn=button("Responder no privado");LinearLayout.LayoutParams lpAct=new LinearLayout.LayoutParams(-1,-2);lpAct.topMargin=dp(8);panel.addView(privBtn,lpAct);
            privBtn.setOnClickListener(v->{
                if(holder[0]!=null)holder[0].dismiss();
                long senderId=m.optLong("sender",0);String senderName=m.optString("sender_name","Conversa");
                if(senderId<=0||senderId==uid)return;
                target=senderId;targetName=senderName;chat();setReplyFromMessage(m,uid,true);if(input!=null)input.requestFocus();
            });
        }
        boolean unavail=m.optBoolean("e2ee_unavailable",false);
        if(!unavail&&ChatPresentation.canEditMessage(own,false,m.optString("media_kind",""),m.optLong("created",0),System.currentTimeMillis()/1000L)){
            Button editBtn=button("Editar");LinearLayout.LayoutParams lpAct=new LinearLayout.LayoutParams(-1,-2);lpAct.topMargin=dp(8);panel.addView(editBtn,lpAct);
            editBtn.setOnClickListener(v->{if(holder[0]!=null)holder[0].dismiss();showEditMessageDialog(m);});
        }
        if(!unavail){
            Button fwdBtn=button("Encaminhar");LinearLayout.LayoutParams lpAct=new LinearLayout.LayoutParams(-1,-2);lpAct.topMargin=dp(8);panel.addView(fwdBtn,lpAct);
            fwdBtn.setOnClickListener(v->{if(holder[0]!=null)holder[0].dismiss();showForwardDialog(m);});
        }
        boolean isPinned=currentPinned!=null&&currentPinned.optLong("id",0)==mid;
        Button pinBtn=button(isPinned?"Desafixar aviso":"Fixar no topo");LinearLayout.LayoutParams lpPin=new LinearLayout.LayoutParams(-1,-2);lpPin.topMargin=dp(8);panel.addView(pinBtn,lpPin);
        pinBtn.setOnClickListener(v->{if(holder[0]!=null)holder[0].dismiss();if(isPinned)confirmUnpinMessage();else pinMessage(mid);});
        String copyable=unavail?"":ChatPresentation.copyableText(false,m.optString("media_kind",""),m.optString("body",""));
        if(!copyable.isEmpty()){
            Button copyBtn=button("Copiar");LinearLayout.LayoutParams lpCopy=new LinearLayout.LayoutParams(-1,-2);lpCopy.topMargin=dp(8);panel.addView(copyBtn,lpCopy);
            copyBtn.setOnClickListener(v->{
                if(holder[0]!=null)holder[0].dismiss();
                ClipboardManager cm=getSystemService(ClipboardManager.class);
                if(cm!=null){cm.setPrimaryClip(ClipData.newPlainText("Mensagem FamilyChat",copyable));Toast.makeText(this,"Texto copiado",Toast.LENGTH_SHORT).show();}
            });
        }
        if(own){
            Button delBtn=button("Apagar");delBtn.setTextColor(0xffffb4ab);LinearLayout.LayoutParams lpDel=new LinearLayout.LayoutParams(-1,-2);lpDel.topMargin=dp(8);panel.addView(delBtn,lpDel);
            delBtn.setOnClickListener(v->{if(holder[0]!=null)holder[0].dismiss();confirmDeleteMessage(mid);});
        }
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Ações da mensagem").setView(panel).setNegativeButton("Fechar",null).create();
        holder[0]=dialog;
        showTracked(dialog);
    }
    void load(){if(!logged||listing||fetching||messages==null)return;fetching=true;long dest=target,uid=Api.prefs(this).getLong("uid",0),anchor=historyAnchor;String session=Api.token(this);ScrollView current=scroll;
        io.execute(()->{JSONArray queued;
            try{queued=Outbox.list(this,uid,dest);}catch(Exception ex){queued=new JSONArray();}
            final JSONArray pending=anchor==0?queued:new JSONArray();
            if(anchor==0){
                JSONArray cached=LocalHistory.get(this,session,uid,dest);
                if(cached!=null)E2eeStore.decryptArrayInPlace(this,cached);
                runOnUiThread(()->{if(logged&&!listing&&scroll==current&&target==dest&&historyAnchor==0&&session.equals(Api.token(this))&&loadedTarget!=dest){historySnapshot=cached==null?new JSONArray():cached;render(historySnapshot,dest,pending,false);}});
            }
            try{JSONObject res=Api.callSession(this,"/v1/history",anchor==0?Api.obj("target",dest):Api.obj("target",dest,"anchor",anchor),session);
                JSONArray latest=res.getJSONArray("messages");
                E2eeStore.decryptArrayInPlace(this,latest);
                boolean more=res.optBoolean("has_more",false);
                JSONObject pinned=res.optJSONObject("pinned");
                E2eeStore.decryptPinnedInPlace(this,pinned);
                JSONArray typingArr=res.optJSONArray("typing");
                long peerAvatar=res.optLong("avatar_updated",0);
                if(anchor==0)LocalHistory.put(this,session,uid,dest,latest);
                runOnUiThread(()->{fetching=false;if(!logged||listing||!session.equals(Api.token(this)))return;if(scroll!=current||target!=dest||historyAnchor!=anchor){load();return;}
                    currentPinned=pinned;updatePinnedBanner();
                    updateChatSubtitle(typingArr);
                    if(dest>0&&peerAvatar!=chatAvatarVersion){avatarVersions.put(dest,peerAvatar);refreshChatAvatar(peerAvatar);}
                    if(anchor==0){
                        if(loadedTarget==dest&&lastSeenTailId>0&&!isNearBottom()&&!forceScrollToBottom){
                            for(int i=0;i<latest.length();i++){
                                JSONObject m=latest.optJSONObject(i);
                                if(m!=null&&m.optLong("id",0)>lastSeenTailId&&m.optLong("sender",0)!=uid&&!m.optBoolean("deleted",false))unseenTailCount++;
                            }
                        }
                        boolean expanded=loadedTarget==dest&&historySnapshot.length()>0&&latest.length()>0&&historySnapshot.optJSONObject(0)!=null&&latest.optJSONObject(0)!=null&&historySnapshot.optJSONObject(0).optLong("id")<latest.optJSONObject(0).optLong("id");
                        historySnapshot=expanded?mergeHistoryWindow(historySnapshot,latest):latest;
                        long maxId=lastSeenTailId;
                        for(int i=0;i<historySnapshot.length();i++){
                            JSONObject m=historySnapshot.optJSONObject(i);
                            if(m!=null&&m.optLong("id",0)>maxId)maxId=m.optLong("id",0);
                        }
                        lastSeenTailId=maxId;
                        hasMoreOlder=(expanded?hasMoreOlder:more)&&historySnapshot.length()<ChatPresentation.MAX_HISTORY_MESSAGES;
                        syncReplyWithHistory(historySnapshot,uid);
                        render(historySnapshot,dest,pending,true);
                        updateScrollBottomButton();
                        ackBatch(latest,uid,session);
                    }else{
                        hasMoreOlder=more;
                        syncReplyWithHistory(latest,uid);
                        render(latest,dest,pending,true);
                        updateScrollBottomButton();
                    }
                });}
            catch(Exception e){runOnUiThread(()->{fetching=false;if(!logged||listing||!session.equals(Api.token(this)))return;if(scroll!=current||target!=dest||historyAnchor!=anchor){load();return;}if(e instanceof Api.Failure&&((Api.Failure)e).status==401){endLocalSession();}else if(anchor!=0){if(jumpToAnchor){error(e);returnToRecent();}}else render(loadedTarget==dest?historySnapshot:new JSONArray(),dest,pending,false);});}});
    }
    void render(JSONArray a,long dest,JSONArray pending,boolean connected){String raw=a.toString()+pending.toString()+connected+hasMoreOlder+loadingOlder;status.setText(targetName+(connected?"":" • sem conexão"));if(raw.equals(lastJson)&&loadedTarget==dest&&!jumpToAnchor&&!preservePrependScroll&&!forceScrollToBottom)return;if(userSeekingAudio){deferredAudioRender=true;return;}boolean keepPrepend=preservePrependScroll;int oldH=prependOldHeight,oldPrependY=prependOldY;preservePrependScroll=false;boolean atBottom=forceScrollToBottom||(!keepPrepend&&historyAnchor==0&&(loadedTarget!=dest||isNearBottom()));forceScrollToBottom=false;int oldY=scroll.getScrollY();lastJson=raw;loadedTarget=dest;audioRowViews.clear();rowViewsByMid.clear();bubbleViewsByMid.clear();messages.removeAllViews();long uid=Api.prefs(this).getLong("uid",0);java.util.Set<String> confirmed=new java.util.HashSet<>();String lastDay="";View selected=null;
        if(hasMoreOlder&&historyAnchor==0&&a.length()>0&&a.length()<ChatPresentation.MAX_HISTORY_MESSAGES){
            Button loadOlder=button(loadingOlder?"Carregando…":"Carregar mensagens anteriores");
            loadOlder.setEnabled(!loadingOlder);loadOlder.setMinHeight(dp(42));loadOlder.setMinimumHeight(dp(42));loadOlder.setTextSize(13);loadOlder.setTextColor(ACCENT);loadOlder.setBackground(rippleStroke(SURFACE,BORDER,20));
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.gravity=Gravity.CENTER_HORIZONTAL;lp.setMargins(0,dp(4),0,dp(10));
            messages.addView(loadOlder,lp);
            loadOlder.setOnClickListener(v->loadOlderMessages());
        }
        int maxTextW=bubbleMaxWidth()-dp(28);
        for(int i=0;i<a.length();i++){JSONObject m=a.optJSONObject(i);if(m==null)continue;boolean own=m.optLong("sender")==uid;long mid=m.optLong("id");boolean deleted=m.optBoolean("deleted",false);if(own)confirmed.add(m.optString("client_id"));
            String day=new SimpleDateFormat("dd/MM/yyyy",Locale.getDefault()).format(new Date(m.optLong("created")*1000));if(!day.equals(lastDay)){TextView date=text(day,12);date.setGravity(Gravity.CENTER);date.setTextColor(MUTED);date.setTypeface(null,Typeface.BOLD);date.setBackground(rounded(0xff1c2a38,16));date.setPadding(dp(14),dp(5),dp(14),dp(5));LinearLayout.LayoutParams dlp=new LinearLayout.LayoutParams(-2,-2);dlp.gravity=Gravity.CENTER_HORIZONTAL;dlp.setMargins(0,dp(10),0,dp(10));messages.addView(date,dlp);lastDay=day;}
            LinearLayout bubble=vertical();bubble.setPadding(dp(14),dp(10),dp(14),dp(10));GradientDrawable bg=roundedCorners(own?BUBBLE_OUT:BUBBLE_IN,20,20,own?6:20,own?20:6);bubble.setBackground(bg);
            if(mid==flashHighlightMid)bg.setStroke(dp(2),0xffffd54f);
            else if(mid==historyAnchor)bg.setStroke(dp(2),ACCENT);
            View rowView;
            if(deleted){
                LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-2,-2);p.gravity=own?Gravity.END:Gravity.START;p.setMargins(dp(4),dp(4),dp(4),dp(6));messages.addView(bubble,p);
                rowView=bubble;
            }else{
                SwipeReplyRow swipeRow=new SwipeReplyRow(this,bubble,own,()->{setReplyFromMessage(m,uid);if(input!=null)input.requestFocus();});
                LinearLayout.LayoutParams srLp=new LinearLayout.LayoutParams(-1,-2);srLp.bottomMargin=dp(3);
                messages.addView(swipeRow,srLp);
                rowView=swipeRow;
            }
            if(mid==historyAnchor)selected=rowView;
            rowViewsByMid.put(mid,rowView);
            bubbleViewsByMid.put(mid,bubble);
            TextView label=text((own?"Você":m.optString("sender_name"))+(!deleted&&m.optInt("important")!=0?" • Importante":""),12);label.setTypeface(null,Typeface.BOLD);label.setTextColor(own?0xffb8f2e3:ACCENT);label.setPadding(0,0,0,dp(2));bubble.addView(label);
            if(!deleted&&m.optBoolean("forwarded",false)){
                TextView fwdTag=text("↪ Encaminhada",11);fwdTag.setTextColor(MUTED);fwdTag.setTypeface(null,Typeface.ITALIC);fwdTag.setPadding(0,0,0,dp(2));bubble.addView(fwdTag);
            }
            if(!m.isNull("reply_preview")&&m.has("reply_preview")){
                LinearLayout quoteBox=new LinearLayout(this);quoteBox.setOrientation(LinearLayout.HORIZONTAL);quoteBox.setBackground(rounded(own?0xff144a41:0xff223344,12));quoteBox.setPadding(dp(10),dp(8),dp(10),dp(8));
                View qStripe=new View(this);qStripe.setBackground(rounded(ACCENT,2));
                LinearLayout.LayoutParams qslp=new LinearLayout.LayoutParams(dp(3),-1);qslp.rightMargin=dp(8);quoteBox.addView(qStripe,qslp);
                LinearLayout qContent=vertical();
                boolean fromGroup=m.optBoolean("reply_from_group",false);
                String replySenderName=m.isNull("reply_sender_name")?"":m.optString("reply_sender_name","");
                if(!replySenderName.isEmpty()){
                    boolean replyOwn=!m.isNull("reply_sender")&&m.optLong("reply_sender")==uid;
                    TextView qAuthor=text(ChatPresentation.quoteAuthorLabel(replyOwn,replySenderName,fromGroup),12);qAuthor.setTypeface(null,Typeface.BOLD);qAuthor.setTextColor(ACCENT);qAuthor.setSingleLine(true);qAuthor.setEllipsize(android.text.TextUtils.TruncateAt.END);qAuthor.setMaxWidth(maxTextW-dp(24));
                    qContent.addView(qAuthor);
                }
                TextView qText=text(m.optString("reply_preview"),12);qText.setTextColor(MUTED);qText.setMaxWidth(maxTextW-dp(24));qText.setMaxLines(2);qText.setEllipsize(android.text.TextUtils.TruncateAt.END);
                qContent.addView(qText);
                quoteBox.addView(qContent,new LinearLayout.LayoutParams(-2,-2));
                LinearLayout.LayoutParams qblp=new LinearLayout.LayoutParams(-2,-2);qblp.topMargin=dp(4);qblp.bottomMargin=dp(6);
                bubble.addView(quoteBox,qblp);
                long replyId=m.optLong("reply",0);
                if(replyId>0){quoteBox.setContentDescription("Ir para mensagem citada");quoteBox.setOnClickListener(v->{if(fromGroup)openGroupAnchor(replyId);else jumpToMessage(replyId);});}
            }
            if(deleted){
                if(playingMid==mid||loadingAudioMid==mid)stopAudio();
                imageCache.remove(uid+":"+mid);
                TextView delView=text("Mensagem apagada",15);delView.setTextColor(MUTED);delView.setTypeface(null,Typeface.ITALIC);delView.setPadding(0,dp(4),0,dp(4));bubble.addView(delView);
                String time=new SimpleDateFormat("HH:mm",Locale.getDefault()).format(new Date(m.optLong("created")*1000));
                TextView stamp=text(time,11);stamp.setGravity(Gravity.END);stamp.setTextColor(MUTED);bubble.addView(stamp);
                continue;
            }
            if(m.optInt("important")!=0){TextView flag=text("! Resposta solicitada",11);flag.setTypeface(null,Typeface.BOLD);flag.setTextColor(0xffffcc80);flag.setPadding(0,dp(2),0,dp(4));bubble.addView(flag);}
            String kind=m.optString("media_kind","");
            if(kind.equals("image"))imageBubble(bubble,mid,m.optString("body",""));
            else if(kind.equals("audio"))audioBubble(bubble,mid);
            else{TextView body=text(m.optString("body"),16);body.setMaxWidth(maxTextW);body.setLineSpacing(0,1.18f);highlightSearch(body,m.optString("body"));bubble.addView(body);}
            JSONArray reactions=m.optJSONArray("reactions");
            if(reactions!=null&&reactions.length()>0){
                HorizontalScrollView rxScroll=new HorizontalScrollView(this);rxScroll.setHorizontalScrollBarEnabled(false);
                LinearLayout rxRow=new LinearLayout(this);rxRow.setGravity(Gravity.CENTER_VERTICAL);rxRow.setPadding(0,dp(8),0,dp(2));
                rxScroll.addView(rxRow);
                for(int rIdx=0;rIdx<reactions.length();rIdx++){
                    JSONObject rx=reactions.optJSONObject(rIdx);if(rx==null)continue;
                    String emoji=rx.optString("emoji","");int count=rx.optInt("count",0);boolean mine=rx.optBoolean("mine",false);
                    if(emoji.isEmpty()||count<=0)continue;
                    Button chip=button(emoji+" "+count);chip.setTextSize(13);chip.setTextColor(mine?Color.WHITE:INK);
                    chip.setMinWidth(dp(44));chip.setMinimumWidth(dp(44));chip.setMinHeight(dp(36));chip.setMinimumHeight(dp(36));
                    chip.setPadding(dp(12),0,dp(12),0);
                    chip.setBackground(rippleStroke(mine?0xff165347:SURFACE_ALT,mine?ACCENT:BORDER,16));
                    LinearLayout.LayoutParams clp=new LinearLayout.LayoutParams(-2,dp(36));
                    if(rIdx>0)clp.leftMargin=dp(6);
                    rxRow.addView(chip,clp);
                    chip.setOnClickListener(v->toggleReaction(mid,emoji));
                }
                bubble.addView(rxScroll,new LinearLayout.LayoutParams(-2,-2));
            }
            String time=new SimpleDateFormat("HH:mm",Locale.getDefault()).format(new Date(m.optLong("created")*1000));
            int recipients=m.optInt("recipients"),answered=m.optInt("replied");
            String receipt=own?(m.optInt("important")!=0&&recipients>0?" · "+answered+"/"+recipients+" respostas":answered>0?" · Respondida":m.optInt("seen")>=recipients&&m.optInt("seen")>0?" ✓✓":m.optInt("delivered")>=recipients&&m.optInt("delivered")>0?" ✓✓":" ✓"):"";
            boolean edited=!m.isNull("edited_at")&&m.optLong("edited_at",0)>0;
            TextView stamp=text(ChatPresentation.formatTimestampMeta(time,edited,m.optBoolean("e2ee_active",false),receipt),11);stamp.setGravity(Gravity.END);stamp.setPadding(0,dp(4),0,0);stamp.setTextColor(own&&m.optInt("seen")>0?0xff74c9ff:MUTED);bubble.addView(stamp);
            bubble.setOnLongClickListener(v->{showMessageActions(m);return true;});
            if(!own){
                if(m.optInt("important")!=0&&m.has("my_replied")&&m.optLong("my_replied")==0){Button answer=primaryButton("Responder");answer.setMinHeight(dp(42));answer.setMinimumHeight(dp(42));answer.setTextSize(13.5f);LinearLayout.LayoutParams alp=new LinearLayout.LayoutParams(-2,-2);alp.topMargin=dp(8);bubble.addView(answer,alp);answer.setOnClickListener(v->{setReplyFromMessage(m,uid);if(input!=null)input.requestFocus();});}
                else if(m.optInt("important")!=0&&m.optLong("my_replied")>0){TextView resolved=text("✓ Respondida",11);resolved.setTextColor(ACCENT);resolved.setPadding(0,dp(4),0,0);bubble.addView(resolved);}
            }
        }
        for(int i=0;i<pending.length();i++){JSONObject item=pending.optJSONObject(i);if(item==null||confirmed.contains(item.optString("client_id")))continue;
            LinearLayout bubble=vertical();bubble.setPadding(dp(14),dp(10),dp(14),dp(10));bubble.setBackground(roundedCorners(BUBBLE_OUT,20,20,6,20));LinearLayout.LayoutParams qp=new LinearLayout.LayoutParams(-2,-2);qp.gravity=Gravity.END;qp.setMargins(dp(4),dp(4),dp(4),dp(6));messages.addView(bubble,qp);
            TextView body=text(item.optString("body"),16);body.setMaxWidth(maxTextW);body.setLineSpacing(0,1.18f);bubble.addView(body);
            TextView state=text(item.optBoolean("failed")?item.optString("error"):"◷ Aguardando envio",12);state.setTextColor(0xffffcc80);state.setPadding(0,dp(4),0,0);bubble.addView(state);
            Button discard=button("Descartar");discard.setMinHeight(dp(40));discard.setMinimumHeight(dp(40));discard.setTextSize(13);LinearLayout.LayoutParams dclp=new LinearLayout.LayoutParams(-2,-2);dclp.topMargin=dp(6);bubble.addView(discard,dclp);discard.setOnClickListener(v->new AlertDialog.Builder(this).setTitle("Descartar mensagem pendente?").setMessage("Se o servidor já recebeu a mensagem, descartá-la da fila não apaga a mensagem enviada.").setNegativeButton("Cancelar",null).setPositiveButton("Descartar",(d,w)->{try{Outbox.discard(this,uid,item.optString("client_id"));load();}catch(Exception e){error(e);}}).show());
        }
        if(a.length()==0&&pending.length()==0)messages.addView(text(connected?"Nenhuma mensagem ainda.":"Sem conexão. As mensagens enviadas ficarão na fila.",15));
        ScrollView current=scroll;LinearLayout rows=messages;long anchor=historyAnchor;View focus=jumpToAnchor?selected:null;
        current.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener(){
            public void onGlobalLayout(){
                current.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                if(scroll!=current||messages!=rows||historyAnchor!=anchor)return;
                if(keepPrepend){int delta=rows.getHeight()-oldH;current.scrollTo(0,oldPrependY+Math.max(0,delta));}
                else if(focus!=null&&focus.getParent()==rows){current.scrollTo(0,Math.max(0,focus.getTop()-Math.max(dp(12),(current.getHeight()-focus.getHeight())/2)));jumpToAnchor=false;}
                else if(!jumpToAnchor)current.scrollTo(0,atBottom?Math.max(0,rows.getHeight()-current.getHeight()):oldY);
                updateScrollBottomButton();
            }
        });
    }
}
