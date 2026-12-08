package br.com.dataevo.familychat;

import android.content.Context;
import android.util.AtomicFile;
import org.json.*;
import java.io.*;
import java.util.*;

/** Bounded encrypted snapshots; only available to the currently signed-in account. */
final class LocalHistory {
    static File directory(Context c){return new File(c.getNoBackupFilesDir(),"history");}
    static File file(Context c,long uid,long target){return new File(directory(c),uid+"_"+target+".cache");}
    static JSONArray get(Context c,String session,long uid,long target){
        synchronized(Api.class){try{
            if(session.isEmpty()||!session.equals(Api.token(c))||uid!=Api.prefs(c).getLong("uid",0))return null;
            File f=file(c,uid,target);if(!f.isFile())return null;
            JSONObject data=Outbox.read(f);
            if(System.currentTimeMillis()-data.optLong("saved")>7L*86400000)return null;
            return data.getJSONArray("rows");
        }catch(Exception ignored){return null;}}
    }
    static void put(Context c,String session,long uid,long target,JSONArray rows){
        synchronized(Api.class){try{
            if(session.isEmpty()||!session.equals(Api.token(c))||uid!=Api.prefs(c).getLong("uid",0))return;
            File dir=directory(c);if(!dir.isDirectory()&&!dir.mkdirs())return;
            JSONObject data=Api.obj("saved",System.currentTimeMillis(),"rows",rows);
            if(data.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>1500000)return;
            Outbox.write(file(c,uid,target),data);
            File[] files=dir.listFiles((d,n)->n.endsWith(".cache"));if(files==null)return;
            Arrays.sort(files,Comparator.comparingLong(File::lastModified));
            for(int i=0;i<files.length-12;i++)new AtomicFile(files[i]).delete();
        }catch(Exception ignored){}}
    }
    static void clear(Context c){
        File[] files=directory(c).listFiles();
        if(files!=null)for(File f:files)if(f.isFile())f.delete();
    }
}
