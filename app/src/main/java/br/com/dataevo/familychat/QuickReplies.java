package br.com.dataevo.familychat;

final class QuickReplies {
    static final String[] OPTIONS={"Estou bem 👍","OK 👍","Já vou","Estou ocupado"};
    static boolean valid(int index){return index>=0&&index<OPTIONS.length;}
    static String clientId(long mid,int index){return "quick-reply-"+mid+"-"+index;}
}
