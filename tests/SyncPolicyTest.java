package br.com.dataevo.familychat;

public class SyncPolicyTest {
    static void expect(boolean value){if(!value)throw new AssertionError("Sync policy");}
    public static void main(String[] args){
        for(int code:new int[]{400,403,404,409,413})expect(SyncPolicy.permanent(code));
        for(int code:new int[]{401,408,429,500,503,200})expect(!SyncPolicy.permanent(code));
        expect(SyncPolicy.delay(1)==2000);
        expect(SyncPolicy.delay(6)==60000);
        expect(SyncPolicy.delay(100)==60000);
        System.out.println("SyncPolicy: 14 assertions passed");
    }
}
