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
        expect(ChatPresentation.imageCaption(null).isEmpty());
        expect(ChatPresentation.imageCaption("").isEmpty());
        expect(ChatPresentation.imageCaption("   ").isEmpty());
        expect(ChatPresentation.imageCaption("📷 Imagem").isEmpty());
        expect(ChatPresentation.imageCaption("mídia").isEmpty());
        expect(ChatPresentation.imageCaption("  Almoço em família  ").equals("Almoço em família"));
        expect(ChatPresentation.formatDuration(-5000).equals("00:00"));
        expect(ChatPresentation.formatDuration(0).equals("00:00"));
        expect(ChatPresentation.formatDuration(9000).equals("00:09"));
        expect(ChatPresentation.formatDuration(65000).equals("01:05"));
        expect(ChatPresentation.formatDuration(120000).equals("02:00"));
        expect(ChatPresentation.nextSpeedIndex(0)==1);
        expect(ChatPresentation.nextSpeedIndex(1)==2);
        expect(ChatPresentation.nextSpeedIndex(2)==0);
        expect(ChatPresentation.speedValue(0)==1.0f);
        expect(ChatPresentation.speedValue(1)==1.5f);
        expect(ChatPresentation.speedValue(2)==2.0f);
        expect(ChatPresentation.speedLabel(0).equals("1x"));
        expect(ChatPresentation.speedLabel(1).equals("1.5x"));
        expect(ChatPresentation.speedLabel(2).equals("2x"));
        expect(ChatPresentation.conversationPreview("image","📷 Imagem",false,false,"Ana").equals("📷 Imagem"));
        expect(ChatPresentation.conversationPreview("image","Bolo pronto",false,false,"Ana").equals("📷 Bolo pronto"));
        expect(ChatPresentation.conversationPreview("image","Bolo pronto",true,true,"Ana").equals("Você: 📷 Bolo pronto"));
        expect(ChatPresentation.conversationPreview("image","Bolo pronto",false,true,"Ana").equals("Ana: 📷 Bolo pronto"));
        expect(ChatPresentation.conversationPreview("audio","🎤 Mensagem de voz",false,true,"Ana").equals("Ana: 🎤 Mensagem de voz"));
        expect(ChatPresentation.conversationPreview("","Oi!",true,false,"Ana").equals("Você: Oi!"));
        expect(ChatPresentation.REACTION_EMOJIS.length==6);
        expect(ChatPresentation.REACTION_LABELS.length==6);
        expect(ChatPresentation.isReactionAllowed("👍"));
        expect(ChatPresentation.isReactionAllowed("❤️"));
        expect(ChatPresentation.isReactionAllowed("\u2764"));
        expect(!ChatPresentation.isReactionAllowed("🔥"));
        expect(!ChatPresentation.isReactionAllowed(""));
        expect(!ChatPresentation.isReactionAllowed(null));
        expect(ChatPresentation.normalizeReaction("\u2764").equals("❤️"));
        expect(ChatPresentation.copyableText(true,"","Texto").isEmpty());
        expect(ChatPresentation.copyableText(false,"audio","🎤 Mensagem de voz").isEmpty());
        expect(ChatPresentation.copyableText(false,"image","📷 Imagem").isEmpty());
        expect(ChatPresentation.copyableText(false,"image","  Foto legal  ").equals("Foto legal"));
        expect(ChatPresentation.copyableText(false,"","  Olá família  ").equals("Olá família"));
        expect(ChatPresentation.formatReactionSummary("👍",new String[]{"Ana","Bruno"}).equals("👍 Ana, Bruno"));
        expect(ChatPresentation.formatReactionSummary("👍",new String[]{}).isEmpty());
        expect(ChatPresentation.mergeWindowStart(120,500)==0);
        expect(ChatPresentation.mergeWindowStart(540,500)==40);
        System.out.println("ChatPresentation: 52 assertions passed");
    }
}
