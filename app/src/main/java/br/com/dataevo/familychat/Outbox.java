package br.com.dataevo.familychat;

import android.content.Context;
import android.util.AtomicFile;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;

/** Durable, encrypted, account-scoped queue. One sender per process. */
final class Outbox {
    private static final ExecutorService worker=Executors.newSingleThreadExecutor();
    private static boolean draining;
    private static long nextAttempt;
    private static int failures;
    static File directory(Context c,long uid)throws IOException{
        if(uid<=0)throw new IOException("Sessão inválida");
        File dir=new File(c.getNoBackupFilesDir(),"outbox/"+uid);
        if(!dir.isDirectory()&&!dir.mkdirs()&&!dir.isDirectory())throw new IOException("Não foi possível abrir a fila");
        return dir;
    }
    static File[] files(Context c,long uid)throws IOException{
        File[] items=directory(c,uid).listFiles((dir,name)->name.matches("[a-zA-Z0-9-]{8,64}\\.msg"));
        if(items==null)throw new IOException("Não foi possível ler a fila");
        Arrays.sort(items,Comparator.comparingLong(File::lastModified).thenComparing(File::getName));
        return items;
    }
    static JSONObject read(File f)throws Exception{
        byte[] bytes=new AtomicFile(f).readFully();
        if(bytes.length<28||bytes.length>2_200_000)throw new IOException("Registro inválido");
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,Api.key(),new GCMParameterSpec(128,bytes,0,12));
        return new JSONObject(new String(cipher.doFinal(bytes,12,bytes.length-12),StandardCharsets.UTF_8));
    }
    static void write(File f,JSONObject entry)throws Exception{
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,Api.key());
        byte[] data=cipher.doFinal(entry.toString().getBytes(StandardCharsets.UTF_8));
        AtomicFile atomic=new AtomicFile(f);FileOutputStream out=atomic.startWrite();
        try{out.write(cipher.getIV());out.write(data);atomic.finishWrite(out);}
        catch(Exception e){atomic.failWrite(out);throw e;}
    }
    static synchronized void enqueue(Context c,long uid,JSONObject payload)throws Exception{
        String id=payload.getString("client_id");
        if(!id.matches("[a-zA-Z0-9-]{8,64}"))throw new IOException("Identificador inválido");
        File f=new File(directory(c,uid),id+".msg");
        if(f.exists())return;
        File[] current=files(c,uid);long size=0;
        for(File item:current)size+=item.length();
        if(current.length>=30||size+payload.toString().length()*3L>24L*1024*1024)throw new IOException("Fila cheia. Aguarde o envio ou descarte mensagens pendentes.");
        write(f,Api.obj("payload",payload,"created",System.currentTimeMillis(),"failed",false));
    }
    static synchronized JSONArray list(Context c,long uid,long target)throws Exception{
        JSONArray result=new JSONArray();
        for(File f:files(c,uid)){
            JSONObject entry=read(f),payload=entry.getJSONObject("payload");
            if(target>=0&&payload.getLong("target")!=target)continue;
            String kind=payload.optString("media_kind","");
            String display;
            if(kind.equals("image")){
                String raw=payload.has("caption")?payload.optString("caption",""):payload.optString("body","");
                String cap=ChatPresentation.imageCaption(raw);
                display=cap.isEmpty()?"📷 Imagem":"📷 "+cap;
            }else if(kind.equals("audio")){
                display="🎤 Mensagem de voz";
            }else{
                display=payload.optString("body");
            }
            result.put(Api.obj("client_id",payload.getString("client_id"),"target",payload.getLong("target"),
                "body",display,
                "failed",entry.optBoolean("failed"),"error",entry.optString("error"),"created",entry.optLong("created")));
        }
        return result;
    }
    static synchronized void discard(Context c,long uid,String id)throws Exception{
        if(!id.matches("[a-zA-Z0-9-]{8,64}"))throw new IOException("Identificador inválido");
        if(draining)throw new IOException("Envio em andamento. Tente novamente.");
        new AtomicFile(new File(directory(c,uid),id+".msg")).delete();
    }
    static synchronized void kick(Context context){
        if(draining||android.os.SystemClock.elapsedRealtime()<nextAttempt)return;
        Context c=context.getApplicationContext();
        final String session;final long uid;
        synchronized(Api.class){session=Api.token(c);uid=Api.prefs(c).getLong("uid",0);}
        if(session.isEmpty()||uid<=0)return;
        draining=true;
        worker.execute(()->{
            boolean retry=false;
            try{
                int sent=0;
                for(File f:files(c,uid)){
                    if(sent>=5||!session.equals(Api.token(c)))break;
                    JSONObject entry;
                    synchronized(Outbox.class){entry=read(f);}
                    if(entry.optBoolean("failed"))continue;
                    JSONObject payload=entry.getJSONObject("payload");
                    JSONObject wire=entry.optJSONObject("wire_payload");
                    if(wire==null){
                        E2eeStore.PreparedPayload prep=E2eeStore.prepareSendPayload(c,session,uid,payload);
                        wire=prep.wirePayload;
                        synchronized(Outbox.class){entry.put("wire_payload",wire);write(f,entry);}
                    }
                    try{
                        Api.callSession(c,"/v1/send",wire,session);
                        synchronized(Outbox.class){new AtomicFile(f).delete();}
                        sent++;
                        new android.os.Handler(android.os.Looper.getMainLooper()).post(()->{if(session.equals(Api.token(c)))MessageService.sent(payload.optLong("target"));});
                    }catch(Exception ex){
                        if(ex instanceof Api.Failure){
                            int status=((Api.Failure)ex).status;
                            if(SyncPolicy.permanent(status)){
                                synchronized(Outbox.class){entry.put("failed",true);entry.put("error","Envio recusado ("+status+")");write(f,entry);}
                                continue;
                            }
                        }
                        retry=true;break;
                    }
                }
            }catch(Exception ex){retry=true;}
            finally{synchronized(Outbox.class){
                failures=retry?Math.min(failures+1,6):0;
                nextAttempt=retry?android.os.SystemClock.elapsedRealtime()+SyncPolicy.delay(failures):0;
                draining=false;
            }}
        });
    }
}
