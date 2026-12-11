package br.com.dataevo.familychat;

import java.util.Locale;

final class ChatPresentation {
    private static final int[] COLORS={0xff254b46,0xff42466e,0xff6b3c52,0xff654c32,0xff28516b,0xff4c4268};
    private static final float[] SPEEDS={1.0f,1.5f,2.0f};
    private static final String[] SPEED_LABELS={"1x","1.5x","2x"};
    static final String[] REACTION_EMOJIS={"👍","❤️","😂","😮","😢","🙏"};
    static final String[] REACTION_LABELS={"Curtir","Amei","Rir","Surpresa","Triste","Obrigado"};
    static final int MAX_HISTORY_MESSAGES=500;
    public static final long EDIT_WINDOW_SECONDS=900L;
    public static final int AVATAR_MAX_BYTES=196608;
    public static final int AVATAR_MAX_DIMENSION=384;
    public static final int SCROLL_BOTTOM_THRESHOLD_DP=160;
    public static final long TYPING_THROTTLE_MS=3000L;
    public static final long TYPING_IDLE_MS=3500L;
    private static String[] cleanNames(String[] names){
        if(names==null||names.length==0)return new String[0];
        int count=0;
        for(String n:names)if(n!=null&&!n.trim().isEmpty())count++;
        if(count==0)return new String[0];
        String[] out=new String[count];
        int i=0;
        for(String n:names)if(n!=null&&!n.trim().isEmpty())out[i++]=n.trim();
        return out;
    }
    private static String joinAction(String[] clean,String verb){
        if(clean.length==0)return "";
        if(clean.length==1)return clean[0]+" "+verb;
        if(clean.length==2)return clean[0]+" e "+clean[1]+" "+verb;
        return clean[0]+", "+clean[1]+" e mais "+(clean.length-2)+" "+verb;
    }
    static String formatTypingSubtitle(String[] typingNames,String[] recordingNames){
        String[] rec=cleanNames(recordingNames);
        String[] typ=cleanNames(typingNames);
        String recStr=joinAction(rec,"gravando áudio...");
        String typStr=joinAction(typ,"digitando...");
        if(!recStr.isEmpty()&&!typStr.isEmpty())return recStr+" · "+typStr;
        return !recStr.isEmpty()?recStr:typStr;
    }
    static boolean shouldShowScrollToBottom(int distanceFromBottomPx,int thresholdPx,boolean anchored,int unseenCount){
        return anchored||unseenCount>0||distanceFromBottomPx>Math.max(0,thresholdPx);
    }
    static String formatScrollToBottomLabel(int unseenCount){
        if(unseenCount<=0)return "↓";
        if(unseenCount>99)return "↓ 99+";
        return "↓ "+unseenCount;
    }
    static int exifRotationDegrees(int exifOrientation){
        switch(exifOrientation){
            case 3:
            case 4:return 180;
            case 5:
            case 6:return 90;
            case 7:
            case 8:return 270;
            default:return 0;
        }
    }
    static boolean exifFlipHorizontal(int exifOrientation){
        return exifOrientation==2||exifOrientation==4||exifOrientation==5||exifOrientation==7;
    }
    static int[] centerCropSquareBounds(int width,int height){
        if(width<=0||height<=0)return new int[]{0,0,0};
        int side=Math.min(width,height);
        return new int[]{(width-side)/2,(height-side)/2,side};
    }
    static boolean canEditMessage(boolean own,boolean deleted,String mediaKind,long createdEpochSec,long nowEpochSec){
        return own&&!deleted&&!"audio".equals(mediaKind)&&createdEpochSec>0L&&(nowEpochSec-createdEpochSec)<=EDIT_WINDOW_SECONDS;
    }
    static String editableText(String mediaKind,String body){
        if("image".equals(mediaKind))return imageCaption(body);
        return body==null?"":body;
    }
    static boolean canReplyPrivately(long chatTarget,boolean own,boolean deleted){
        return chatTarget==0L&&!own&&!deleted;
    }
    static String quoteAuthorLabel(boolean own,String senderName,boolean fromGroup){
        String base=replyAuthorLabel(own,senderName);
        return fromGroup?"Família · "+base:base;
    }
    static String pinnedBannerTitle(boolean own,String senderName){
        return "📌 Fixada · "+replyAuthorLabel(own,senderName);
    }
    static String formatTimestampMeta(String time,boolean edited,String receipt){
        return formatTimestampMeta(time,edited,false,receipt);
    }
    static String formatTimestampMeta(String time,boolean edited,boolean e2ee,String receipt){
        String t=time==null?"":time;
        String r=receipt==null?"":receipt;
        return t+(e2ee?" 🔒":"")+(edited?" · editada":"")+r;
    }
    static String normalizeReaction(String emoji){
        if(emoji==null)return "";
        String clean=emoji.trim();
        return clean.equals("\u2764")?"❤️":clean;
    }
    static boolean isReactionAllowed(String emoji){
        String norm=normalizeReaction(emoji);
        for(String allowed:REACTION_EMOJIS)if(allowed.equals(norm))return true;
        return false;
    }
    static String copyableText(boolean deleted,String mediaKind,String body){
        if(deleted||"audio".equals(mediaKind))return "";
        if("image".equals(mediaKind))return imageCaption(body);
        return body==null?"":body.trim();
    }
    static String formatReactionSummary(String emoji,String[] names){
        if(emoji==null||emoji.isEmpty()||names==null||names.length==0)return "";
        StringBuilder sb=new StringBuilder(emoji).append(' ');
        boolean first=true;
        for(String n:names){
            if(n==null||n.trim().isEmpty())continue;
            if(!first)sb.append(", ");
            sb.append(n.trim());
            first=false;
        }
        return first?"":sb.toString();
    }
    static int mergeWindowStart(int totalCount,int maxCount){
        if(maxCount<=0||totalCount<=maxCount)return 0;
        return totalCount-maxCount;
    }
    static String replyAuthorLabel(boolean own,String senderName){
        if(own)return "Você";
        String clean=senderName==null?"":senderName.trim();
        return clean.isEmpty()?"Mensagem":clean;
    }
    static String replySnippet(String mediaKind,String body){
        if("image".equals(mediaKind)){
            String cap=imageCaption(body);
            if(cap.isEmpty())return "📷 Imagem";
            String single="📷 "+cap.replace("\r\n"," ").replace('\n',' ').replace('\r',' ').trim();
            return single.length()>160?single.substring(0,159)+"…":single;
        }
        if("audio".equals(mediaKind))return "🎤 Mensagem de voz";
        String clean=body==null?"":body.replace("\r\n"," ").replace('\n',' ').replace('\r',' ').trim();
        return clean.length()>160?clean.substring(0,159)+"…":clean;
    }
    static boolean shouldStartSwipeReply(float dx,float dy,float touchSlop){
        return dx>touchSlop&&dx>Math.abs(dy)*1.5f;
    }
    static float swipeTranslation(float rawDx,float triggerPx,float maxDragPx){
        if(rawDx<=0f)return 0f;
        if(rawDx<=triggerPx)return rawDx;
        return Math.min(maxDragPx,triggerPx+(rawDx-triggerPx)*0.25f);
    }
    static String initials(String name){
        String clean=name==null?"":name.trim();
        if(clean.isEmpty())return "?";
        String[] parts=clean.split("\\s+");
        String first=new String(Character.toChars(parts[0].codePointAt(0)));
        String last=parts.length>1?new String(Character.toChars(parts[parts.length-1].codePointAt(0))):"";
        return (first+last).toUpperCase(Locale.ROOT);
    }
    static int avatarColor(long id){return COLORS[(int)Math.floorMod(id,(long)COLORS.length)];}
    static String imageCaption(String body){
        if(body==null)return "";
        String clean=body.trim();
        if(clean.isEmpty()||clean.equals("📷 Imagem")||clean.equals("mídia"))return "";
        return clean;
    }
    static String formatDuration(long ms){
        long clamped=Math.max(0L,ms);
        long totalSec=clamped/1000L;
        long minutes=totalSec/60L;
        long seconds=totalSec%60L;
        return String.format(Locale.ROOT,"%02d:%02d",minutes,seconds);
    }
    static int nextSpeedIndex(int idx){
        return (Math.floorMod(idx,SPEEDS.length)+1)%SPEEDS.length;
    }
    static float speedValue(int idx){
        return SPEEDS[Math.floorMod(idx,SPEEDS.length)];
    }
    static String speedLabel(int idx){
        return SPEED_LABELS[Math.floorMod(idx,SPEED_LABELS.length)];
    }
    static String conversationPreview(String mediaKind,String body,boolean own,boolean group,String senderName){
        String prefix;
        if(own)prefix="Você: ";
        else if(group&&senderName!=null&&!senderName.trim().isEmpty())prefix=senderName.trim()+": ";
        else prefix="";
        String content;
        if("image".equals(mediaKind)){
            String cap=imageCaption(body);
            content=cap.isEmpty()?"📷 Imagem":"📷 "+cap;
        }else if("audio".equals(mediaKind)){
            content="🎤 Mensagem de voz";
        }else{
            content=body==null?"":body;
        }
        return prefix+content;
    }
    static String formatDeviceLabel(String manufacturer,String model){
        String mfg=cleanDevicePart(manufacturer);
        String mdl=cleanDevicePart(model);
        String combined;
        if(mfg.isEmpty()&&mdl.isEmpty()){
            combined="Android";
        }else if(mfg.isEmpty()){
            combined=mdl;
        }else if(mdl.isEmpty()){
            combined=capitalizeWord(mfg);
        }else if(mdl.toLowerCase(Locale.ROOT).startsWith(mfg.toLowerCase(Locale.ROOT))){
            combined=capitalizeWord(mdl);
        }else{
            combined=capitalizeWord(mfg)+" "+mdl;
        }
        return combined.length()>64?combined.substring(0,64).trim():combined;
    }
    private static String cleanDevicePart(String raw){
        if(raw==null)return "";
        StringBuilder sb=new StringBuilder();
        boolean prevSpace=true;
        for(int i=0;i<raw.length();i++){
            char ch=raw.charAt(i);
            if(ch<32||ch==127)ch=' ';
            if(Character.isWhitespace(ch)){
                if(!prevSpace){sb.append(' ');prevSpace=true;}
            }else{
                sb.append(ch);prevSpace=false;
            }
        }
        return sb.toString().trim();
    }
    private static String capitalizeWord(String value){
        if(value.isEmpty())return value;
        char first=value.charAt(0);
        if(Character.isLowerCase(first))return Character.toUpperCase(first)+value.substring(1);
        return value;
    }
    static String formatSessionLastSeen(long lastSeenEpochSec,long nowEpochSec){
        if(lastSeenEpochSec<=0L)return "Recente";
        long diff=Math.max(0L,nowEpochSec-lastSeenEpochSec);
        if(diff<60L)return "Ativo agora";
        if(diff<3600L)return "Há "+(diff/60L)+" min";
        if(diff<86400L)return "Há "+(diff/3600L)+" h";
        if(diff<86400L*30L){
            long days=diff/86400L;
            return days==1L?"Há 1 dia":"Há "+days+" dias";
        }
        long months=Math.max(1L,diff/(86400L*30L));
        return months==1L?"Há 1 mês":"Há "+months+" meses";
    }
}
