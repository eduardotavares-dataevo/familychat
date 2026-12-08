package br.com.dataevo.familychat;

import java.util.Locale;

final class ChatPresentation {
    private static final int[] COLORS={0xff254b46,0xff42466e,0xff6b3c52,0xff654c32,0xff28516b,0xff4c4268};
    static String initials(String name){
        String clean=name==null?"":name.trim();
        if(clean.isEmpty())return "?";
        String[] parts=clean.split("\\s+");
        String first=new String(Character.toChars(parts[0].codePointAt(0)));
        String last=parts.length>1?new String(Character.toChars(parts[parts.length-1].codePointAt(0))):"";
        return (first+last).toUpperCase(Locale.ROOT);
    }
    static int avatarColor(long id){return COLORS[(int)Math.floorMod(id,(long)COLORS.length)];}
}
