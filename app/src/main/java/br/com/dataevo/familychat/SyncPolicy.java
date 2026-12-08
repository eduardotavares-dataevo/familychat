package br.com.dataevo.familychat;

final class SyncPolicy {
    static boolean permanent(int status){return status>=400&&status<500&&status!=401&&status!=408&&status!=429;}
    static long delay(int failures){return Math.min(60000L,1000L<<Math.min(6,Math.max(0,failures)));}
}
