package br.com.dataevo.familychat;

public final class ChatPresentationTest {
    static void expect(boolean condition){if(!condition)throw new AssertionError("Chat presentation");}
    public static void main(String[] args){
        expect(ChatPresentation.initials(" Eduardo  Tavares ").equals("ET"));
        expect(ChatPresentation.initials("álex").equals("Á"));
        expect(ChatPresentation.initials("").equals("?"));
        expect(ChatPresentation.initials(null).equals("?"));
        expect(ChatPresentation.initials("🙂 Filho").equals("🙂F"));
        expect(ChatPresentation.avatarColor(1)==ChatPresentation.avatarColor(1));
        expect(ChatPresentation.avatarColor(1)!=ChatPresentation.avatarColor(2));
        expect(ChatPresentation.avatarColor(Long.MIN_VALUE)!=0);
        System.out.println("ChatPresentation: 8 assertions passed");
    }
}
