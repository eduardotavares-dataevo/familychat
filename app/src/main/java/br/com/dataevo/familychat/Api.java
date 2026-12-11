package br.com.dataevo.familychat;
import android.content.*;
import android.security.keystore.*;
import android.util.Base64;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

final class Api {
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("family",0);}
    static String endpoint(Context c){return prefs(c).getString("endpoint","https://familychat.dataevo.com.br");}
    static JSONObject obj(Object... p) throws Exception {JSONObject j=new JSONObject();for(int i=0;i<p.length;i+=2)j.put((String)p[i],p[i+1]);return j;}
    static synchronized SecretKey key() throws Exception {
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);
        if(!ks.containsAlias("family_session")){
            KeyGenerator g=KeyGenerator.getInstance("AES","AndroidKeyStore");
            g.init(new KeyGenParameterSpec.Builder("family_session",KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());g.generateKey();
        }
        return (SecretKey)ks.getKey("family_session",null);
    }
    static synchronized void save(Context c,String token,long uid) throws Exception {
        Cipher cp=Cipher.getInstance("AES/GCM/NoPadding");cp.init(Cipher.ENCRYPT_MODE,key());
        String value=Base64.encodeToString(cp.getIV(),Base64.NO_WRAP)+":"+Base64.encodeToString(cp.doFinal(token.getBytes(StandardCharsets.UTF_8)),Base64.NO_WRAP);
        if(!prefs(c).edit().putString("session",value).putLong("uid",uid).remove("session_admin").remove("cursor").commit())throw new IOException("Não foi possível salvar a sessão");
        c.getSystemService(android.app.NotificationManager.class).cancelAll();
    }
    static synchronized String token(Context c){
        try{String v=prefs(c).getString("session","");if(v.isEmpty())return "";String[] a=v.split(":");
            Cipher cp=Cipher.getInstance("AES/GCM/NoPadding");cp.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,Base64.decode(a[0],Base64.NO_WRAP)));
            return new String(cp.doFinal(Base64.decode(a[1],Base64.NO_WRAP)),StandardCharsets.UTF_8);
        }catch(Exception e){return "";}
    }
    static synchronized void clear(Context c){LocalHistory.clear(c);E2eeStore.clearAll(c);prefs(c).edit().remove("session").remove("uid").remove("session_admin").remove("cursor").commit();c.getSystemService(android.app.NotificationManager.class).cancelAll();}
    static synchronized boolean clearIfCurrent(Context c,String session){if(session.isEmpty()||!session.equals(token(c)))return false;clear(c);return true;}
    static synchronized boolean saveCursor(Context c,String session,long cursor){if(session.isEmpty()||!session.equals(token(c)))return false;return prefs(c).edit().putLong("cursor",cursor).commit();}
    static synchronized void cacheRole(Context c,String session,boolean admin){if(!session.isEmpty()&&session.equals(token(c)))prefs(c).edit().putBoolean("session_admin",admin).apply();}
    static boolean isAdmin(Context c){return prefs(c).getBoolean("session_admin",false);}
    static String reminderKey(Context c){return "repeat_requests_"+prefs(c).getLong("uid",0);}
    static boolean repeatRequests(Context c){return ReminderPolicy.repeatEnabled(isAdmin(c),prefs(c).getBoolean(reminderKey(c),true));}
    static void setRepeatRequests(Context c,boolean enabled){if(isAdmin(c))prefs(c).edit().putBoolean(reminderKey(c),enabled).apply();}
    static boolean screenSecure(Context c){return prefs(c).getBoolean("screen_secure",true);}
    static void setScreenSecure(Context c,boolean enabled){prefs(c).edit().putBoolean("screen_secure",enabled).apply();}
    static class Failure extends IOException {final int status;Failure(int s,String m){super(m);status=s;}}
    static JSONObject call(Context c,String path,JSONObject body,boolean auth) throws Exception {
        return callSession(c,path,body,auth?token(c):null);
    }
    static JSONObject callSession(Context c,String path,JSONObject body,String session) throws Exception {
        URL url=new URL(endpoint(c)+path);if(!"https".equals(url.getProtocol()))throw new IOException("HTTPS obrigatório");
        HttpsURLConnection h=(HttpsURLConnection)url.openConnection();
        h.setInstanceFollowRedirects(false);h.setConnectTimeout(10000);h.setReadTimeout(30000);
        h.setRequestProperty("Accept","application/json");
        if(session!=null){if(session.isEmpty())throw new Failure(401,"Entre novamente");h.setRequestProperty("Authorization","Bearer "+session);}
        try{
            if(body!=null){h.setRequestMethod("POST");h.setDoOutput(true);h.setRequestProperty("Content-Type","application/json");byte[] b=body.toString().getBytes(StandardCharsets.UTF_8);h.setFixedLengthStreamingMode(b.length);try(OutputStream o=h.getOutputStream()){o.write(b);}}
            int status=h.getResponseCode();InputStream in=status>=400?h.getErrorStream():h.getInputStream();
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            if(in!=null)try(InputStream s=in){byte[] b=new byte[8192];int n;while((n=s.read(b))!=-1){out.write(b,0,n);if(out.size()>2_500_000)throw new IOException("Resposta grande demais");}}
            JSONObject r;try{r=new JSONObject(out.toString("UTF-8"));}catch(Exception e){throw new Failure(status,"Servidor indisponível");}
            if(status!=200)throw new Failure(status,r.optString("error","Servidor indisponível"));return r;
        }finally{h.disconnect();}
    }
    static byte[] callBytes(Context c,String path,String session) throws Exception {
        URL url=new URL(endpoint(c)+path);if(!"https".equals(url.getProtocol()))throw new IOException("HTTPS obrigatório");
        HttpsURLConnection h=(HttpsURLConnection)url.openConnection();
        h.setInstanceFollowRedirects(false);h.setConnectTimeout(10000);h.setReadTimeout(20000);
        h.setRequestProperty("Accept","image/jpeg");
        if(session==null||session.isEmpty())throw new Failure(401,"Entre novamente");
        h.setRequestProperty("Authorization","Bearer "+session);
        try{
            int status=h.getResponseCode();InputStream in=status>=400?h.getErrorStream():h.getInputStream();
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            if(in!=null)try(InputStream s=in){byte[] b=new byte[8192];int n;while((n=s.read(b))!=-1){out.write(b,0,n);if(out.size()>262144)throw new IOException("Resposta grande demais");}}
            if(status!=200){
                String msg="Servidor indisponível";
                try{msg=new JSONObject(out.toString("UTF-8")).optString("error",msg);}catch(Exception ignored){}
                throw new Failure(status,msg);
            }
            return out.toByteArray();
        }finally{h.disconnect();}
    }
}
