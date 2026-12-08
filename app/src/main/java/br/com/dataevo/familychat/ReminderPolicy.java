package br.com.dataevo.familychat;

final class ReminderPolicy {
    static final int MAX_SHOWS=3;
    static final long SNOOZE_MS=60*1000L;
    static final long CARD_MS=60*1000L;
    static boolean repeatEnabled(boolean admin,boolean preference){return !admin||preference;}
    static boolean eligible(int shown,long next,long now,boolean repeat){
        return shown>=0&&shown<MAX_SHOWS&&(shown==0||repeat)&&now>=next;
    }
    static long delay(int shown,long next,long now,boolean repeat){
        if(!repeat||shown>=MAX_SHOWS||next<=now)return -1;
        return next-now;
    }
}
