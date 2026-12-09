package br.com.dataevo.familychat;

import java.util.Locale;

final class ChatPresentation {
    private static final int[] COLORS={0xff254b46,0xff42466e,0xff6b3c52,0xff654c32,0xff28516b,0xff4c4268};
    private static final float[] SPEEDS={1.0f,1.5f,2.0f};
    private static final String[] SPEED_LABELS={"1x","1.5x","2x"};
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
}
