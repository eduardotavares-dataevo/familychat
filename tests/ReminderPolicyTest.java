package br.com.dataevo.familychat;

public final class ReminderPolicyTest {
    static void expect(boolean condition){if(!condition)throw new AssertionError("Reminder policy");}
    public static void main(String[] args){
        long now=1000000, next=now+ReminderPolicy.SNOOZE_MS;
        expect(ReminderPolicy.eligible(0,0,now,true));
        expect(ReminderPolicy.eligible(0,0,now,false));
        expect(!ReminderPolicy.eligible(1,next,now,true));
        expect(ReminderPolicy.delay(1,next,now,true)==60000);
        expect(ReminderPolicy.eligible(1,next,next,true));
        expect(ReminderPolicy.eligible(2,0,now,true));
        expect(!ReminderPolicy.eligible(3,0,now,true));
        expect(ReminderPolicy.delay(3,next,now,true)==-1);
        expect(!ReminderPolicy.eligible(1,0,now,false));
        expect(ReminderPolicy.delay(1,next,now,false)==-1);
        expect(ReminderPolicy.repeatEnabled(false,false));
        expect(ReminderPolicy.repeatEnabled(false,true));
        expect(!ReminderPolicy.repeatEnabled(true,false));
        expect(ReminderPolicy.repeatEnabled(true,true));
        System.out.println("ReminderPolicy: 14 assertions passed");
    }
}
