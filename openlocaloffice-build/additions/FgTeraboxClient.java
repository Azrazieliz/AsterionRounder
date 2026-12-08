package com.openlocal.office.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Native TeraBox cloud access, independent of PC connectivity.
 * Portable client intended for reuse by AsterionCore. The supplied ndus
 * session cookie is encrypted using Android Keystore, never sent to logs, JS,
 * third-party providers or file URLs. First-page responses are independent of
 * whole-folder enumeration; callers advance pages in the background.
 */
public final class FgTeraboxClient {
    private static final String KEY_ALIAS="fg_terabox_ndus_v1";
    private static final String API="https://www.terabox.com";
    private static final int PAGE=100;
    private final Context app;
    private final SharedPreferences prefs;
    private final java.util.concurrent.atomic.AtomicInteger thumbnailWrites=
        new java.util.concurrent.atomic.AtomicInteger();
    private final Map<String,String> thumbUrls=Collections.synchronizedMap(
        new LinkedHashMap<String,String>(1200,0.75f,true){
            @Override protected boolean removeEldestEntry(Map.Entry<String,String> oldest){
                return size()>1600;
            }
        });
    // A short-lived hot page index avoids repeatedly inflating the same
    // ~100-entry cloud metadata page for every nearby thumbnail miss.
    // Bound both count and age; disk cache remains canonical and survives restarts.
    private static final class HotPage {
        final JSONArray rows;
        final long loadedAt;
        HotPage(JSONArray rows,long loadedAt){this.rows=rows;this.loadedAt=loadedAt;}
    }
    private final Map<String,HotPage> hotPages=
        new LinkedHashMap<String,HotPage>(48,0.75f,true){
            @Override protected boolean removeEldestEntry(Map.Entry<String,HotPage> oldest){
                return size()>32;
            }
        };
    private void cacheHotPage(String key,JSONArray rows){
        synchronized(hotPages){
            hotPages.put(key,new HotPage(rows,android.os.SystemClock.elapsedRealtime()));
        }
    }
    public FgTeraboxClient(Context context){
        app=context.getApplicationContext();
        prefs=app.getSharedPreferences("fg_terabox_secure",Context.MODE_PRIVATE);
    }
    public static int pageSize(){return PAGE;}
    private SecretKey key() throws Exception {
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        SecretKey existing=(SecretKey)ks.getKey(KEY_ALIAS,null);
        if(existing!=null)return existing;
        KeyGenerator gen=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return gen.generateKey();
    }
    public synchronized boolean setCookie(String userInput){
        if(userInput==null)return false;
        String token=userInput.trim();
        java.util.regex.Matcher found=java.util.regex.Pattern
            .compile("(?:^|;\\s*)ndus=([^;]+)",java.util.regex.Pattern.CASE_INSENSITIVE)
            .matcher(token);
        if(found.find())token=found.group(1).trim();
        else if(token.contains(";")||token.contains("="))return false;
        if(token.length()<12||token.length()>8192||token.contains("\n")||
           token.contains("\r")||token.contains(" "))return false;
        try{
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,key());
            byte[] ciphertext=cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
            fgWriteJsToken="";fgWriteJsTokenTime=0L;
            synchronized(hotPages){hotPages.clear();}
            linkCache.clear();thumbUrls.clear();
            prefs.edit().putString("preview_scope",java.util.UUID.randomUUID().toString())
                .putString("ndus",Base64.encodeToString(ciphertext,Base64.NO_WRAP))
                .putString("iv",Base64.encodeToString(cipher.getIV(),Base64.NO_WRAP))
                .apply();
            return true;
        }catch(Exception error){
            android.util.Log.w("FG_TERA","Keystore failed: "+error.getClass().getSimpleName());
            return false;
        }
    }
    public synchronized void disconnect(){
        fgWriteJsToken="";fgWriteJsTokenTime=0L;
        linkCache.clear();thumbUrls.clear();
        synchronized(hotPages){hotPages.clear();}
        prefs.edit().remove("ndus").remove("iv").remove("preview_scope").apply();
    }
    public boolean configured(){return prefs.contains("ndus")&&prefs.contains("iv");}
    // Random UUID is rotated on reconnect and is NOT the ndus token.
    // Scoped private metadata pages can never leak between TeraBox accounts.
    public String metadataScope(){return prefs.getString("preview_scope","");}
    private String cookie() throws Exception{
        String ciphertext=prefs.getString("ndus",null);
        String iv=prefs.getString("iv",null);
        if(ciphertext==null||iv==null)throw new IOException("TeraBox account is not connected");
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,
            Base64.decode(iv,Base64.NO_WRAP)));
        return "ndus="+new String(cipher.doFinal(
            Base64.decode(ciphertext,Base64.NO_WRAP)),StandardCharsets.UTF_8);
    }
    private static String safePath(String path){
        if(path==null||path.isEmpty()||"/".equals(path))return "/";
        if(!path.startsWith("/")||path.contains("\r")||path.contains("\n")||
            path.contains("\\")||path.contains("/../")||path.endsWith("/..")||
            path.contains("/./")||path.endsWith("/."))throw new IllegalArgumentException("Invalid cloud path");
        return path;
    }
    private static String typeFor(String name){
        String low=name.toLowerCase(Locale.ROOT);
        if(low.endsWith(".png"))return "image/png";
        if(low.endsWith(".webp"))return "image/webp";
        if(low.endsWith(".gif"))return "image/gif";
        if(low.endsWith(".avif"))return "image/avif";
        if(low.endsWith(".jpg")||low.endsWith(".jpeg"))return "image/jpeg";
        if(low.endsWith(".pdf"))return "application/pdf";
        if(low.endsWith(".mp4"))return "video/mp4";
        if(low.endsWith(".webm"))return "video/webm";
        if(low.endsWith(".zip"))return "application/zip";
        return "application/octet-stream";
    }
    public static boolean image(String path){
        return typeFor(path).startsWith("image/");
    }
    public static String mime(String path){return typeFor(path);}
    private JSONObject api(String endpoint,Map<String,String> args) throws Exception{
        return api(endpoint,args,null);
    }
    private JSONObject api(String endpoint,Map<String,String> args,String scope) throws Exception{
        String session=scope==null?cookie():rangeCookie(scope);
        Uri.Builder url=Uri.parse(API+endpoint).buildUpon();
        url.appendQueryParameter("app_id","250528")
            .appendQueryParameter("channel","dubox")
            .appendQueryParameter("clienttype","0");
        for(Map.Entry<String,String> entry:args.entrySet())
            url.appendQueryParameter(entry.getKey(),entry.getValue());
        HttpURLConnection connection=(HttpURLConnection)new URL(url.build().toString()).openConnection();
        connection.setConnectTimeout(8500);
        connection.setReadTimeout(35000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Cookie",session);
        connection.setRequestProperty("Referer",API+"/");
        connection.setRequestProperty("X-Requested-With","XMLHttpRequest");
        connection.setRequestProperty("Accept","application/json, text/plain, */*");
        connection.setRequestProperty("User-Agent","Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36");
        try{
            int status=connection.getResponseCode();
            if(status!=200)throw new IOException("TeraBox HTTP "+status);
            try(InputStream input=connection.getInputStream();
                ByteArrayOutputStream output=new ByteArrayOutputStream()){
                byte[] buffer=new byte[32768];int n,total=0;
                while((n=input.read(buffer))>=0){
                    total+=n;
                    if(total>5*1024*1024)throw new IOException("Cloud response exceeds metadata limit");
                    output.write(buffer,0,n);
                }
                JSONObject json=new JSONObject(output.toString("UTF-8"));
                int error=json.optInt("errno",0);
                if(error!=0)throw new IOException("TeraBox error code "+error+
                    (error==2?" (session may have expired)":""));
                if(scope!=null)requireRangeScope(scope);
                return json;
            }
        }finally{connection.disconnect();}
    }

    private volatile String fgWriteJsToken="";
    private volatile long fgWriteJsTokenTime=0L;
    private static final class ExpiredCloudJsToken extends IOException {
        ExpiredCloudJsToken(int status){super("Cloud write token expired: "+status);}
    }
    /** The token is obtained from the already authorized TeraBox account,
     * never stored on disk, shared with JavaScript or written to logs.
     */
    // Session-authenticated web bootstrap: the standard API endpoints remain
    // independent and existing cloud read/stream behavior stays untouched.
    private volatile String fgWriteBase=API;
    private static final String[] WRITE_BASES={
        "https://www.terabox.com","https://www.terabox.app",
        "https://1024terabox.com"
    };
    private static final String[] WRITE_AGENTS={
        "terabox;1.37.0.7;PC;PC-Windows;10.0.22631;WindowsTeraBox",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
    };
    private static boolean permittedWriteHost(String host){
        if(host==null)return false;
        String value=host.toLowerCase(Locale.ROOT);
        return value.equals("terabox.com")||
               value.equals("www.terabox.com")||
               value.equals("terabox.app")||
               value.equals("www.terabox.app")||
               value.equals("1024terabox.com")||
               value.equals("www.1024terabox.com");
    }
    private static String parseCloudJsToken(String html)throws Exception {
        if(html==null||html.isEmpty())return "";
        final String[] markers={
            "function%20fn%28a%29%7Bwindow.jsToken%20%3D%20a%7D%3Bfn%28%22",
            "fn%28%22"
        };
        for(String marker:markers){
            int begin=html.indexOf(marker);
            if(begin<0)continue;
            int from=begin+marker.length(),to=html.indexOf("%22%29",from);
            if(to>from&&to-from<2048){
                String token=URLDecoder.decode(html.substring(from,to),"UTF-8");
                if(acceptableCloudToken(token))return token;
            }
        }
        java.util.regex.Matcher m=java.util.regex.Pattern.compile(
            "(?:window\\.)?jsToken\\s*[=:]\\s*['\"]([^'\"\\r\\n]{12,1024})['\"]")
            .matcher(html);
        if(m.find()&&acceptableCloudToken(m.group(1)))return m.group(1);
        return "";
    }
    private static boolean acceptableCloudToken(String token){
        return token!=null&&token.length()>=12&&token.length()<=1024&&
            token.indexOf('\r')<0&&token.indexOf('\n')<0&&token.indexOf(' ')<0;
    }
    private String cloudWebToken(String base,String userAgent)throws Exception {
        URL url=new URL(base+"/");
        for(int hop=0;hop<4;hop++){
            if(!"https".equalsIgnoreCase(url.getProtocol())||
                !permittedWriteHost(url.getHost()))return "";
            HttpURLConnection web=(HttpURLConnection)url.openConnection();
            web.setInstanceFollowRedirects(false);
            web.setConnectTimeout(5500);
            web.setReadTimeout(10000);
            web.setRequestProperty("Cookie",cookie());
            web.setRequestProperty("Referer",base+"/");
            web.setRequestProperty("User-Agent",userAgent);
            web.setRequestProperty("Accept","text/html,application/xhtml+xml,*/*");
            web.setRequestProperty("Accept-Encoding","identity");
            try {
                int status=web.getResponseCode();
                if(status==301||status==302||status==303||
                   status==307||status==308){
                    String location=web.getHeaderField("Location");
                    if(location==null||location.length()>2048)return "";
                    URL follow=new URL(url,location);
                    if(!permittedWriteHost(follow.getHost())||
                       !"https".equalsIgnoreCase(follow.getProtocol()))return "";
                    url=follow;continue;
                }
                if(status!=200)return "";
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                try(InputStream in=web.getInputStream()){
                    byte[] buf=new byte[8192];int n;
                    while((n=in.read(buf))!=-1){
                        if(out.size()+n>5*1024*1024)return "";
                        out.write(buf,0,n);
                    }
                }
                String token=parseCloudJsToken(out.toString("UTF-8"));
                if(!token.isEmpty())fgWriteBase="https://"+url.getHost();
                return token;
            }finally{web.disconnect();}
        }
        return "";
    }
    private synchronized String currentCloudJsToken()throws Exception{
        if(!fgWriteJsToken.isEmpty()&&
           System.currentTimeMillis()-fgWriteJsTokenTime<10L*60*1000L)
            return fgWriteJsToken;
        // Never claim a write failed before checking authenticated endpoints.
        // Some regions redirect or forbid the web home while /api/list works.
        fgWriteJsToken="";
        fgWriteBase=API;
        for(String base:WRITE_BASES){
            for(String agent:WRITE_AGENTS){
                String candidate="";
                try{candidate=cloudWebToken(base,agent);}
                catch(IOException blocked){
                    android.util.Log.d("FG_TERA_WRITE",
                        "Cloud web bootstrap unavailable for "+base);
                }
                if(acceptableCloudToken(candidate)){
                    fgWriteJsToken=candidate;
                    fgWriteJsTokenTime=System.currentTimeMillis();
                    return candidate;
                }
            }
        }
        // No bogus static token: try an authenticated cookie-only write once
        // and let the actual provider status determine whether it is supported.
        fgWriteJsTokenTime=System.currentTimeMillis();
        return "";
    }
    /** Cookie and write token are paired; refresh once only on a rejection
     * that explicitly indicates an expired write token.
     */
    private JSONObject postCloud(String endpoint,Map<String,String> query,
                                 Map<String,String> fields)throws Exception{
        try{return postCloudOnce(endpoint,query,fields);}
        catch(ExpiredCloudJsToken rejected){
            synchronized(this){fgWriteJsToken="";fgWriteJsTokenTime=0L;}
            try{return postCloudOnce(endpoint,query,fields);}
            catch(ExpiredCloudJsToken again){
                throw new IOException("TeraBox requires a valid write jsToken; authenticated web bootstrap unavailable");
            }
        }
    }
    private JSONObject postCloudOnce(String endpoint,Map<String,String> query,
                                    Map<String,String> fields)throws Exception{
        String token=currentCloudJsToken();
        Uri.Builder url=Uri.parse(fgWriteBase+endpoint).buildUpon()
            .appendQueryParameter("app_id","250528")
            .appendQueryParameter("web","1")
            .appendQueryParameter("channel","dubox")
            .appendQueryParameter("clienttype","0");
        if(!token.isEmpty())url.appendQueryParameter("jsToken",token);
        for(Map.Entry<String,String> arg:query.entrySet())
            url.appendQueryParameter(arg.getKey(),arg.getValue());
        HttpURLConnection conn=(HttpURLConnection)new URL(url.build().toString()).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8500);
        conn.setReadTimeout(45000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Cookie",cookie());
        conn.setRequestProperty("Referer",API+"/");
        conn.setRequestProperty("X-Requested-With","XMLHttpRequest");
        conn.setRequestProperty("Accept","application/json");
        conn.setRequestProperty("User-Agent","Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36");
        conn.setRequestProperty("Content-Type","application/x-www-form-urlencoded; charset=UTF-8");
        StringBuilder form=new StringBuilder();
        for(Map.Entry<String,String> field:fields.entrySet()){
            if(form.length()>0)form.append('&');
            form.append(java.net.URLEncoder.encode(field.getKey(),"UTF-8"));
            form.append('=');
            form.append(java.net.URLEncoder.encode(field.getValue(),"UTF-8"));
        }
        byte[] data=form.toString().getBytes(StandardCharsets.UTF_8);
        if(data.length>8192)throw new IOException("Cloud operation too large");
        try {
            conn.setFixedLengthStreamingMode(data.length);
            try(OutputStream out=conn.getOutputStream()){out.write(data);}
            int status=conn.getResponseCode();
            if(status!=200)throw new IOException("Cloud operation HTTP "+status);
            try(InputStream in=conn.getInputStream();
                ByteArrayOutputStream out=new ByteArrayOutputStream()){
                byte[] block=new byte[4096];int count;
                while((count=in.read(block))>=0){
                    if(out.size()+count>128*1024)
                        throw new IOException("Cloud response too large");
                    out.write(block,0,count);
                }
                JSONObject response=new JSONObject(out.toString("UTF-8"));
                int error=response.optInt("errno",-1);
                if(error==4000023||error==450016)
                    throw new ExpiredCloudJsToken(error);
                if(error!=0)
                    throw new IOException("Cloud operation rejected: "+error);
                if(response.optJSONObject("info")!=null&&
                   response.getJSONObject("info").optInt("errno",0)!=0)
                    throw new IOException("Cloud operation reported nested failure");
                return response;
            }
        }finally{conn.disconnect();}
    }
    /** Explicitly create a destination directory. Never overwrite existing. */
    public void createDirectory(String path)throws Exception {
        String safe=safePath(path);
        if("/".equals(safe))return;
        Map<String,String> query=new LinkedHashMap<>();
        query.put("a","commit");
        Map<String,String> form=new LinkedHashMap<>();
        form.put("path",safe);form.put("isdir","1");
        form.put("block_list","[]");
        postCloud("/api/create",query,form);
    }
    /** Fail-closed server-side move with source and destination verification. */
    public void moveFileChecked(String source,String directory,String name,
                                long expectedSize)throws Exception {
        String from=safePath(source),dest=safePath(directory);
        if(from.equals("/")||dest.equals("/")||name==null||
            name.isBlank()||name.contains("/")||name.contains("\\")||
            name.equals(".")||name.equals("..")||
            from.equals(dest+"/"+name))
            throw new IllegalArgumentException("Invalid move");
        JSONArray files=new JSONArray();
        files.put(new JSONObject().put("path",from).put("dest",dest)
            .put("newname",name));
        Map<String,String> query=new LinkedHashMap<>();
        query.put("onnest","fail");query.put("opera","move");
        Map<String,String> form=new LinkedHashMap<>();
        form.put("async","0");form.put("filelist",files.toString());
        form.put("ondup","fail");
        postCloud("/api/filemanager",query,form);
        String target=dest+"/"+name;
        JSONObject readBack=fileDetails(target);
        if(!target.equals(readBack.optString("path","")))
            throw new IOException("Move response unverified: destination path");
        long remoteSize=readBack.optLong("size",-1);
        if(expectedSize>=0&&remoteSize!=expectedSize)
            throw new IOException("Move response unverified: destination size");
    }


    /**
     * Explicit owner-selected deletion of one cloud file. Request is sent
     * only after the original and a surviving matching copy were validated
     * by the organizer. Never called by scheduled sorting.
     *
     * TeraBox's filemanager/delete can move the file to its recycle bin;
     * actual recovery is provider-dependent. Verify absence before counting.
     */
    public void deleteDuplicateChecked(String path,String knownMd5,long knownSize)
            throws Exception {
        String safe=safePath(path);
        if(safe.equals("/")||knownSize<0||knownMd5==null||
           !knownMd5.matches("[0-9a-f]{32}"))
            throw new IllegalArgumentException("Invalid duplicate deletion request");
        JSONObject original=fileDetails(safe);
        String remoteMd5=original.optString("md5","").toLowerCase(Locale.ROOT);
        if(!knownMd5.equals(remoteMd5)||original.optLong("size",-1)!=knownSize)
            throw new IOException("Original content has changed; deletion refused");
        Map<String,String> query=new LinkedHashMap<>();
        query.put("opera","delete");
        query.put("onnest","fail");
        Map<String,String> form=new LinkedHashMap<>();
        form.put("async","0");
        form.put("filelist",new JSONArray().put(safe).toString());
        JSONObject response=postCloud("/api/filemanager",query,form);
        JSONArray info=response.optJSONArray("info");
        if(info!=null){
            for(int i=0;i<info.length();i++){
                JSONObject row=info.optJSONObject(i);
                if(row!=null&&row.optInt("errno",0)!=0)
                    throw new IOException("TeraBox rejected file deletion");
            }
        }
        // Metadata endpoint is authoritative for newly missing paths.
        // Unknown transport errors are not reported as confirmed deletion.
        JSONObject reread;
        try{reread=fileDetails(safe);}
        catch(IOException absent){
            // The provider can return a generic metadata failure, so the
            // result remains unverified until a fresh parent listing confirms.
            reread=null;
        }
        if(reread!=null&&reread.optString("path","").equals(safe))
            throw new IOException("TeraBox still reports the selected file");
        String parent=safe.substring(0,safe.lastIndexOf('/'));
        if(parent.isEmpty())parent="/";
        boolean stillListed=false;
        // Fresh listPage bypasses disk metadata cache, and does not fetch media.
        JSONArray listed=listPage(parent,1);
        for(int i=0;i<listed.length();i++){
            JSONObject row=listed.optJSONObject(i);
            if(row!=null&&safe.equals(row.optString("path",""))){
                stillListed=true;break;
            }
        }
        if(stillListed)
            throw new IOException("Deletion unverified: source remains in cloud folder");
        // For directories larger than one page, a single listing cannot prove
        // absence; leave the operation in a review-needed state.
        if(listed.length()>=pageSize())
            throw new IOException("Deletion submitted; verify cloud recycle bin and refresh index");
    }

    /** Fresh metadata for newest incoming items; bypass the browsing cache. */
    public JSONArray listIncomingPage(String path,int page)throws Exception{
        if(page<1||page>20)throw new IllegalArgumentException("Incoming page out of range");
        Map<String,String> args=new LinkedHashMap<>();
        args.put("dir",safePath(path));
        args.put("page",Integer.toString(page));
        args.put("num",Integer.toString(PAGE));
        args.put("order","time");args.put("desc","1");args.put("web","1");
        JSONObject data=api("/api/list",args);
        JSONArray rows=data.optJSONArray("list");
        if(rows==null)throw new IOException("TeraBox incoming listing not available");
        return rows;
    }
    public JSONArray listPage(String path,int page) throws Exception{
        return listPage(path,page,metadataScope());
    }
    JSONArray listPage(String path,int page,String scope) throws Exception{
        if(page<1||page>100000)throw new IllegalArgumentException("Page out of range");
        Map<String,String> args=new LinkedHashMap<>();
        args.put("dir",safePath(path));args.put("page",Integer.toString(page));
        args.put("num",Integer.toString(PAGE));
        args.put("web","1");
        JSONObject result=api("/api/list",args,scope.isEmpty()?null:scope);
        JSONArray rows=result.optJSONArray("list");
        if(rows==null)throw new IOException("TeraBox did not return a file list");
        for(int i=0;i<rows.length();i++){
            JSONObject item=rows.optJSONObject(i);
            if(item==null||item.optInt("isdir",0)==1)continue;
            JSONObject thumbs=item.optJSONObject("thumbs");
            if(thumbs==null)continue;
            String url=thumbs.optString("url3",thumbs.optString("url2",""));
            String cloudPath=item.optString("path","");
            if(!cloudPath.isEmpty()&&(url.startsWith("https://")||
                url.startsWith("http://")))thumbUrls.put(scope+"\n"+cloudPath,url);
        }
        return rows;
    }
    /**
     * Persist DIRECTORY METADATA only. Files and original image pixels are
     * never copied. Reopening a huge library reuses its last short-lived
     * page index, while new/changed entries are rechecked after the TTL.
     */
    public JSONArray listPageCached(String folder,int page)throws Exception{
        final String scope=metadataScope();
        if(scope.isEmpty())return listPage(folder,page);
        String hotKey=scope+"|"+folder+"|"+page;
        synchronized(hotPages){
            HotPage hit=hotPages.get(hotKey);
            if(hit!=null&&android.os.SystemClock.elapsedRealtime()-hit.loadedAt<90000)
                return hit.rows;
        }
        File dir=new File(app.getFilesDir(),"terabox-directory-pages-v1");
        if(!dir.isDirectory()&&!dir.mkdirs())return listPage(folder,page);
        File saved=new File(dir,cacheId(scope+"|"+folder+"|"+page)+".gz");
        long age=System.currentTimeMillis()-saved.lastModified();
        if(saved.isFile()&&age>=0&&age<15L*60*1000L){
            try(java.util.zip.GZIPInputStream in=new java.util.zip.GZIPInputStream(
                new FileInputStream(saved))){
                ByteArrayOutputStream out=new ByteArrayOutputStream(40*1024);
                byte[] buffer=new byte[8192];int n;
                while((n=in.read(buffer))!=-1){
                    if(out.size()+n>1024*1024)throw new IOException("Invalid metadata index");
                    out.write(buffer,0,n);
                }
                JSONArray rows=new JSONArray(out.toString("UTF-8"));
                // Restore signed thumbnail URLs supplied in the original
                // directory listing so one filemetas call per thumbnail
                // is never required merely because the process restarted.
                for(int i=0;i<rows.length();i++){
                    JSONObject item=rows.optJSONObject(i);
                    if(item==null||item.optInt("isdir",0)!=0)continue;
                    JSONObject thumbs=item.optJSONObject("thumbs");
                    if(thumbs==null)continue;
                    String url=thumbs.optString("url3",thumbs.optString("url2",""));
                    String path=item.optString("path","");
                    if(!path.isEmpty()&&url.startsWith("https://"))
                        thumbUrls.put(scope+"\n"+path,url);
                }
                cacheHotPage(hotKey,rows);
                return rows;
            }catch(Exception invalid){saved.delete();}
        }
        JSONArray latest=listPage(folder,page,scope);
        requireRangeScope(scope);
        cacheHotPage(hotKey,latest);
        byte[] bytes=latest.toString().getBytes(StandardCharsets.UTF_8);
        if(bytes.length<=1024*1024){
            File tmp=new File(dir,saved.getName()+"."+java.util.UUID.randomUUID()+".part");
            try(java.util.zip.GZIPOutputStream zip=new java.util.zip.GZIPOutputStream(
                new FileOutputStream(tmp))){
                zip.write(bytes);
            }catch(Exception ex){tmp.delete();return latest;}
            if(!tmp.renameTo(saved)){
                if(saved.exists())saved.delete();
                if(!tmp.renameTo(saved))tmp.delete();
            }
        }
        return latest;
    }

    public JSONObject fileDetails(String path) throws Exception{
        return fileDetails(path,null);
    }
    JSONObject fileDetails(String path,String scope) throws Exception{
        JSONArray names=new JSONArray();names.put(safePath(path));
        Map<String,String> args=new LinkedHashMap<>();
        args.put("target",names.toString());args.put("dlink","1");
        args.put("origin","dlna");
        JSONObject result=api("/api/filemetas",args,scope);
        JSONArray info=result.optJSONArray("info");
        if(info==null||info.length()<1)throw new IOException("TeraBox file metadata unavailable");
        JSONObject details=info.getJSONObject(0);
        if(details.optInt("errno",0)!=0)throw new IOException("TeraBox file is inaccessible");
        return details;
    }
    private static final class Link {
        final String url, revision;
        final long size, timestamp;
        Link(String url,String revision,long size,long timestamp){
            this.url=url;this.revision=revision;this.size=size;this.timestamp=timestamp;
        }
    }
    private final Map<String,Link> linkCache=Collections.synchronizedMap(
        new LinkedHashMap<String,Link>(64,0.75f,true){
            @Override protected boolean removeEldestEntry(Map.Entry<String,Link> entry){
                return size()>128;
            }
        });
    private final Object[] linkLocks=new Object[32];
    { for(int i=0;i<linkLocks.length;i++)linkLocks[i]=new Object(); }
    void requireRangeScope(String scope) throws IOException {
        if(scope==null||scope.isEmpty()||!scope.equals(metadataScope()))
            throw new IOException("TeraBox account changed or disconnected");
    }
    private String rangeCookie(String scope) throws Exception {
        requireRangeScope(scope);
        String value=cookie();
        requireRangeScope(scope);
        return value;
    }
    private static String linkKey(String scope,String path){return scope+"\n"+path;}
    private static String rangeRevision(JSONObject details){
        String digest=details.optString("md5","").toLowerCase(Locale.ROOT);
        String fsid=details.optString("fs_id","");
        long modified=details.optLong("server_mtime",details.optLong("mtime",-1));
        return digest.matches("[0-9a-f]{32}")?"md5:"+digest:
            fsid.matches("[0-9]+")&&modified>0?"item:"+fsid+":"+modified:"";
    }
    void noteFreshRangeMetadata(String scope,JSONArray rows) throws IOException {
        requireRangeScope(scope);
        synchronized(linkCache){
            for(int i=0;i<rows.length();i++){
                JSONObject row=rows.optJSONObject(i);
                if(row==null||row.optInt("isdir",1)!=0)continue;
                String key=linkKey(scope,row.optString("path",""));
                Link known=linkCache.get(key);
                if(known==null)continue;
                long size=row.optLong("size",-1);
                String revision=rangeRevision(row);
                // Invalidate only on a demonstrated change; missing fields
                // in one provider listing are not a new content identity.
                if((size>=0&&known.size!=size)||
                   (!revision.isEmpty()&&!known.revision.isEmpty()&&
                    revision.substring(0,revision.indexOf(':')).equals(
                        known.revision.substring(0,known.revision.indexOf(':')))&&
                    !revision.equals(known.revision)))
                    linkCache.remove(key);
            }
        }
    }
    private Link scopedLink(String safe,String scope,Link rejected) throws Exception {
        requireRangeScope(scope);
        String cacheKey=linkKey(scope,safe);
        Object lock=linkLocks[(cacheKey.hashCode()&Integer.MAX_VALUE)%linkLocks.length];
        synchronized(lock){
            requireRangeScope(scope);
            Link cached=linkCache.get(cacheKey);
            long now=android.os.SystemClock.elapsedRealtime();
            if(cached!=null&&cached!=rejected&&now-cached.timestamp<180000)return cached;
            JSONObject details=fileDetails(safe,scope);
            requireRangeScope(scope);
            String link=details.optString("dlink","");
            if(!link.startsWith("https://")||details.optInt("isdir",0)!=0)
                throw new IOException("TeraBox has not supplied an HTTPS file stream");
            long size=details.optLong("size",-1);
            Link fresh=new Link(link,rangeRevision(details),size,android.os.SystemClock.elapsedRealtime());
            linkCache.put(cacheKey,fresh);
            return fresh;
        }
    }
    /** Snapshot of one active proxy descriptor. On CDN expiry renew only
     * against the same account, size and advertised content revision. */
    final class PinnedFile {
        final String path,scope,revision;
        final long size;
        private Link link;
        private String strongTag;
        private Link resolvedFor;
        private URL resolvedRangeUrl;
        PinnedFile(String path,String scope,long size,Link link){
            this.path=path;this.scope=scope;this.size=size;this.link=link;
            revision=link.revision;
        }
        byte[] read(long offset,int requested) throws Exception {
            return readRange(path,offset,requested,scope,this);
        }
        private synchronized String strongTag(){return strongTag;}
        private synchronized URL startingRangeUrl(Link forLink)throws IOException{
            return resolvedFor==forLink&&resolvedRangeUrl!=null?resolvedRangeUrl:new URL(forLink.url);
        }
        private synchronized boolean hasVerifiedRangeUrl(Link forLink){
            return resolvedFor==forLink&&resolvedRangeUrl!=null;
        }
        private synchronized void recordRangeUrl(Link forLink,URL verifiedUrl){
            if(link==forLink&&"https".equalsIgnoreCase(verifiedUrl.getProtocol())){
                resolvedFor=forLink;resolvedRangeUrl=verifiedUrl;
            }
        }
        private synchronized void forgetRangeUrl(Link forLink){
            if(resolvedFor==forLink){resolvedFor=null;resolvedRangeUrl=null;}
        }
        private synchronized void acceptTag(String header) throws IOException {
            String tag=header==null?"":header.trim();
            boolean strong=tag.length()>=2&&tag.length()<=256&&tag.startsWith("\"")&&tag.endsWith("\"");
            if(strongTag!=null&&(!strong||!strongTag.equals(tag)))
                throw new IOException("TeraBox response revision changed");
            if(strong&&strongTag==null)strongTag=tag;
        }
        private synchronized Link current(Link rejected) throws Exception {
            requireRangeScope(scope);
            if(rejected!=null&&link==rejected){
                if(revision.isEmpty())throw new IOException("Cannot renew an unversioned TeraBox stream");
                Link next=scopedLink(path,scope,rejected);
                if(next.size!=size||!revision.equals(next.revision))
                    throw new IOException("TeraBox file changed; reopen the selected revision");
                forgetRangeUrl(link);
                link=next;
            }
            return link;
        }
    }
    PinnedFile pinRangeFile(String path,String scope,long expectedSize,String expectedMd5) throws Exception {
        String safe=safePath(path);
        if(expectedMd5!=null&&!expectedMd5.matches("[0-9a-f]{32}"))
            throw new IOException("Invalid indexed TeraBox digest");
        String expectedRevision=expectedMd5==null?null:"md5:"+expectedMd5;
        Link link=scopedLink(safe,scope,null);
        // A current catalogue can legitimately be newer than a cached CDN
        // link. Re-resolve once before refusing the exact-snapshot request.
        if(expectedRevision!=null&&(link.size!=expectedSize||!expectedRevision.equals(link.revision)))
            link=scopedLink(safe,scope,link);
        if(link.size<0||expectedSize<0||link.size!=expectedSize||
            (expectedRevision!=null&&!expectedRevision.equals(link.revision)))
            throw new IOException("TeraBox file does not match the indexed identity");
        return new PinnedFile(safe,scope,expectedSize,link);
    }
    /**
     * Open a single persistent HTTPS byte-range response for sequential media
     * decoding. A seek creates a new response, but ordinary reads reuse the
     * existing connection instead of making one HTTP request per 512 KiB.
     * Never downloads, caches or exposes a complete movie.
     */
    public InputStream openRangeStream(String path,long offset) throws Exception {
        if(offset<0)throw new IllegalArgumentException("Negative media offset");
        String safe=safePath(path);
        final String scope=metadataScope();
        Link rejected=null;
        for(int attempt=0;attempt<2;attempt++){
            Link current=scopedLink(safe,scope,rejected);
            URL url=new URL(current.url);
            for(int redirect=0;redirect<7;redirect++){
                if(!"https".equalsIgnoreCase(url.getProtocol()))
                    throw new IOException("Insecure TeraBox media redirect");
                HttpURLConnection c=(HttpURLConnection)url.openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(9000);
                c.setReadTimeout(35000);
                c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36");
                c.setRequestProperty("Referer","https://www.terabox.com/");
                c.setRequestProperty("Range","bytes="+offset+"-");
                c.setRequestProperty("Accept-Encoding","identity");
                String host=url.getHost().toLowerCase(Locale.ROOT);
                if(host.equals("terabox.com")||host.endsWith(".terabox.com")||
                   host.equals("dubox.com")||host.endsWith(".dubox.com")||
                   host.equals("freeterabox.com")||host.endsWith(".freeterabox.com"))
                    c.setRequestProperty("Cookie",rangeCookie(scope));
                try{
                    int status=c.getResponseCode();
                    if(status>=300&&status<400){
                        String location=c.getHeaderField("Location");
                        if(location==null||location.isEmpty())
                            throw new IOException("Missing cloud media redirect");
                        url=new URL(url,location);
                        c.disconnect();
                        continue;
                    }
                    if((status==401||status==403)&&attempt==0){
                        rejected=current;
                        c.disconnect();
                        break;
                    }
                    if(status!=206&&!(status==200&&offset==0))
                        throw new IOException("TeraBox media range HTTP "+status);
                    if(status==206){
                        String contentRange=c.getHeaderField("Content-Range");
                        if(contentRange==null||!contentRange.startsWith("bytes "+offset+"-"))
                            throw new IOException("Cloud media byte-range mismatch");
                    }
                    final InputStream response=c.getInputStream();
                    final HttpURLConnection live=c;
                    requireRangeScope(scope);
                    return new FilterInputStream(response){
                        @Override public int read() throws IOException{
                            requireRangeScope(scope);return super.read();
                        }
                        @Override public int read(byte[] bytes,int offset,int length) throws IOException{
                            requireRangeScope(scope);return super.read(bytes,offset,length);
                        }
                        @Override public void close() throws IOException {
                            try{super.close();}finally{live.disconnect();}
                        }
                    };
                }catch(Exception error){c.disconnect();throw error;}
            }
        }
        throw new IOException("TeraBox media stream authorization unavailable");
    }
    /**
     * Read exactly a bounded region of a TeraBox file, without a whole-file
     * temp copy. HTTP 206 and the matching Content-Range are mandatory for
     * nonzero offsets. This is the random-access contract used by Android's
     * DocumentsProvider for PDF, ZIP64, video and image decoders.
     */
    private static final java.util.regex.Pattern BYTE_RANGE=java.util.regex.Pattern
        .compile("bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)");
    public byte[] readRange(String path,long offset,int requested) throws Exception{
        return readRange(safePath(path),offset,requested,metadataScope(),null);
    }
    private byte[] readRange(String safe,long offset,int requested,String scope,PinnedFile pinned) throws Exception {
        if(offset<0||requested<1||requested>8*1024*1024)
            throw new IllegalArgumentException("Invalid byte range");
        final long last=Math.addExact(offset,requested-1L);
        if(pinned!=null&&last>=pinned.size)throw new IOException("TeraBox range exceeds pinned length");
        Link rejected=null;
        IOException retryFailure=null;
        for(int attempt=0;attempt<2;attempt++){
            Link current=pinned==null?scopedLink(safe,scope,rejected):pinned.current(rejected);
            boolean fromVerifiedRoute=pinned!=null&&pinned.hasVerifiedRangeUrl(current);
            URL url=pinned==null?new URL(current.url):pinned.startingRangeUrl(current);
            for(int redirect=0;redirect<7;redirect++){
                if(!"https".equalsIgnoreCase(url.getProtocol()))
                    throw new IOException("Insecure TeraBox range redirect");
                HttpURLConnection c=(HttpURLConnection)url.openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(9000);c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent","Mozilla/5.0 (Linux; Android) AppleWebKit/537.36");
                c.setRequestProperty("Referer","https://www.terabox.com/");
                c.setRequestProperty("Range","bytes="+offset+"-"+last);
                c.setRequestProperty("Accept-Encoding","identity");
                String etag=pinned==null?null:pinned.strongTag();
                if(etag!=null)c.setRequestProperty("If-Match",etag);
                String host=url.getHost().toLowerCase(Locale.ROOT);
                if(host.equals("terabox.com")||host.endsWith(".terabox.com")||
                   host.equals("dubox.com")||host.endsWith(".dubox.com")||
                   host.equals("freeterabox.com")||host.endsWith(".freeterabox.com"))
                    c.setRequestProperty("Cookie",rangeCookie(scope));
                boolean fullyConsumed=false;
                try{
                    int status=c.getResponseCode();
                    if(status>=300&&status<400){
                        String location=c.getHeaderField("Location");
                        if(location==null||location.isEmpty())throw new IOException("Missing redirect");
                        url=new URL(url,location);
                        continue;
                    }
                    if((status==403||status==401)&&attempt==0){
                        if(pinned!=null)pinned.forgetRangeUrl(current);
                        rejected=current;
                        break;
                    }
                    if(status!=206 && !(status==200&&offset==0)){
                        IOException statusFailure=new IOException("TeraBox range unsupported (HTTP "+status+")");
                        if(attempt==0&&(status==502||status==503||status==504)){
                            if(pinned!=null)pinned.forgetRangeUrl(current);
                            retryFailure=statusFailure;
                            break;
                        }
                        throw statusFailure;
                    }
                    if(pinned!=null&&status!=206&&
                        (offset!=0||requested!=pinned.size||c.getContentLengthLong()!=pinned.size))
                        throw new IOException("TeraBox ignored a pinned byte range");
                    int expected=requested;
                    if(status==206){
                        String range=c.getHeaderField("Content-Range");
                        java.util.regex.Matcher identity=BYTE_RANGE.matcher(range==null?"":range);
                        if(!identity.matches())throw new IOException("Missing TeraBox byte-range identity");
                        long start=Long.parseLong(identity.group(1)),end=Long.parseLong(identity.group(2));
                        long total="*".equals(identity.group(3))?-1:Long.parseLong(identity.group(3));
                        if(start!=offset||end<offset||end>last||(total>=0&&end>=total)||
                            (pinned!=null&&total!=pinned.size))
                            throw new IOException("TeraBox returned an incorrect byte range");
                        expected=(int)(end-offset+1);
                    }
                    byte[] bytes=new byte[expected];
                    try(InputStream in=c.getInputStream()){
                        int read=0;
                        while(read<expected){
                            int n=in.read(bytes,read,expected-read);
                            if(n<=0)throw new IOException("Incomplete TeraBox byte range");
                            read+=n;
                        }
                    }
                    requireRangeScope(scope);
                    if(pinned!=null){
                        pinned.acceptTag(c.getHeaderField("ETag"));
                        pinned.recordRangeUrl(current,url);
                    }
                    // Release to the pool only after the body has closed
                    // and the verified response identity still matches.
                    fullyConsumed=status==206&&c.getContentLengthLong()==expected;
                    return bytes;
                }catch(SocketTimeoutException|SocketException transientFailure){
                    if(attempt!=0)throw transientFailure;
                    if(pinned!=null)pinned.forgetRangeUrl(current);
                    retryFailure=transientFailure;
                    break;
                }catch(IOException unusableRoute){
                    // Some signed redirects are tied to the previous request
                    // headers. Fall back once through the same pinned link,
                    // never to a different content identity.
                    if(attempt!=0||!fromVerifiedRoute)throw unusableRoute;
                    pinned.forgetRangeUrl(current);
                    retryFailure=unusableRoute;
                    break;
                }finally{if(!fullyConsumed)c.disconnect();}
            }
        }
        if(retryFailure!=null)throw retryFailure;
        throw new IOException("TeraBox access denied or too many redirects");
    }
    public InputStream open(String path) throws Exception{
        final String scope=metadataScope();
        URL url=new URL(scopedLink(safePath(path),scope,null).url);
        for(int redirect=0;redirect<7;redirect++){
            if(!"https".equalsIgnoreCase(url.getProtocol()))
                throw new IOException("Insecure cloud file redirect blocked");
            HttpURLConnection stream=(HttpURLConnection)url.openConnection();
            stream.setInstanceFollowRedirects(false);
            stream.setConnectTimeout(12000);stream.setReadTimeout(50000);
            stream.setRequestProperty("User-Agent","Mozilla/5.0 (Linux; Android) AppleWebKit/537.36");
            stream.setRequestProperty("Referer","https://www.terabox.com/");
            String host=url.getHost().toLowerCase(Locale.ROOT);
            // NDUS is sent only to the official TeraBox/Dubox domains.
            // Manual redirects prevent leaking it to arbitrary file CDNs.
            if(host.equals("terabox.com")||host.endsWith(".terabox.com")||
               host.equals("dubox.com")||host.endsWith(".dubox.com")||
                   host.equals("freeterabox.com")||host.endsWith(".freeterabox.com")){
                stream.setRequestProperty("Cookie",rangeCookie(scope));
            }
            try{
                int code=stream.getResponseCode();
                if(code>=300&&code<400){
                    String location=stream.getHeaderField("Location");
                    stream.disconnect();
                    if(location==null||location.isEmpty())
                        throw new IOException("Cloud file redirect has no destination");
                    url=new URL(url,location);continue;
                }
                if(code<200||code>=300)throw new IOException("Cloud download HTTP "+code);
                InputStream raw=stream.getInputStream();
                final HttpURLConnection connected=stream;
                requireRangeScope(scope);
                return new FilterInputStream(raw){
                    @Override public int read() throws IOException{
                        requireRangeScope(scope);return super.read();
                    }
                    @Override public int read(byte[] bytes,int offset,int length) throws IOException{
                        requireRangeScope(scope);return super.read(bytes,offset,length);
                    }
                    @Override public void close() throws IOException{
                        try{super.close();}finally{connected.disconnect();}
                    }
                };
            }catch(Exception e){stream.disconnect();throw e;}
        }
        throw new IOException("Too many cloud download redirects");
    }
    /**
     * Read a cloud-provided thumbnail without downloading a full image.
     * Returned stream is closed by the WebResourceResponse consumer.
     */
    private static String cacheId(String value){
        try{
            byte[] bytes=java.security.MessageDigest.getInstance("SHA-256").digest(
                value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out=new StringBuilder();
            for(byte b:bytes)out.append(String.format(Locale.ROOT,"%02x",b&255));
            return out.toString();
        }catch(Exception ex){return Integer.toHexString(value.hashCode());}
    }
    private File coverDir() throws IOException{
        File dir=new File(app.getFilesDir(),"terabox-thumbnails-v4");
        if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Private thumbnail cache unavailable");
        return dir;
    }
    private void pruneCovers(File shard){
        File[] files=shard.listFiles((d,name)->name.endsWith(".jpg"));
        if(files==null||files.length<20)return;
        // 256 independent hash shards keep each maintenance pass bounded
        // even for 300,000+ private thumbnails. Leave most device space free.
        long quota=Math.min(12L*1024*1024*1024,
            Math.max(128L*1024*1024,shard.getUsableSpace()/4));
        long shardBudget=Math.max(512L*1024,quota/256);
        Arrays.sort(files,Comparator.comparingLong(File::lastModified).reversed());
        long total=0;
        for(int i=0;i<files.length;i++){
            total+=files[i].length();
            if(i>=2400||total>shardBudget)files[i].delete();
        }
    }
    /** Persistent, private, size-bounded thumbnails. No full image downloads. */
    public InputStream openThumbnail(String path) throws Exception{
        return openThumbnail(path,null,-1);
    }
    /**
     * An optional metadata-page hint recovers a batch of up to 100 signed
     * thumbnail URLs from the local page cache. This prevents a separate
     * /api/filemetas network call for every visible thumbnail after the
     * 1600-entry in-memory URL window has rotated out on huge collections.
     * The original file is never downloaded on this code path.
     */
    public InputStream openThumbnail(String path,String folder,int page) throws Exception{
        final String safe=safePath(path);
        final String sourceScope=metadataScope();
        String scope=sourceScope.isEmpty()?"v1":sourceScope;
        File dir=coverDir();
        String key=cacheId(scope+":"+safe);
        File shard=new File(dir,key.substring(0,2));
        if(!shard.isDirectory()&&!shard.mkdirs())
            throw new IOException("Private thumbnail shard unavailable");
        File cached=new File(shard,key+".jpg");
        // Migrate older cache entries on demand. Moving a cached preview
        // preserves its bytes without downloading an original or thumbnail.
        if(!cached.isFile()){
            File oldFlat=new File(dir,key+".jpg");
            File oldV3=new File(new File(app.getCacheDir(),
                "terabox-thumbnails-v3"),key+".jpg");
            for(File old:new File[]{oldFlat,oldV3}){
                if(old.isFile()&&old.length()>50){
                    if(old.renameTo(cached))break;
                    try(InputStream in=new FileInputStream(old);
                        OutputStream out=new FileOutputStream(cached)){
                        byte[] bytes=new byte[16384];int n;
                        while((n=in.read(bytes))!=-1)out.write(bytes,0,n);
                        old.delete();
                    }catch(IOException error){cached.delete();}
                    if(cached.isFile()&&cached.length()>50)break;
                }
            }
        }
        if(cached.isFile()&&cached.length()>50){
            cached.setLastModified(System.currentTimeMillis());
            return new FileInputStream(cached);
        }
        String thumb=thumbUrls.get(sourceScope+"\n"+safe);
        if((thumb==null||thumb.isEmpty())&&folder!=null&&page>0){
            // Most pages are already on disk. Even an expired page costs
            // one metadata request for ~100 files rather than one per image.
            try{listPageCached(folder,page);}catch(Exception metadataError){
                android.util.Log.d("FG_TERA","Thumbnail page refresh unavailable");
            }
            thumb=thumbUrls.get(sourceScope+"\n"+safe);
        }
        if(thumb==null||thumb.isEmpty()){
            JSONObject details=fileDetails(safe);
            JSONObject urls=details.optJSONObject("thumbs");
            if(urls!=null)thumb=urls.optString("url3",urls.optString("url2",urls.optString("url1","")));
        }
        if(thumb==null||thumb.isEmpty())throw new IOException("No server thumbnail");
        URL url=new URL(thumb);
        if(!"https".equalsIgnoreCase(url.getProtocol()))
            throw new IOException("Insecure thumbnail URL");
        // TeraBox may redirect thumbnails to a signed CDN.
        for(int hop=0;hop<6;hop++){
            HttpURLConnection request=(HttpURLConnection)url.openConnection();
            request.setInstanceFollowRedirects(false);
            request.setConnectTimeout(7000);
            request.setReadTimeout(12000);
            request.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36");
            request.setRequestProperty("Referer","https://www.terabox.com/");
            String host=url.getHost().toLowerCase(Locale.ROOT);
            if(host.equals("terabox.com")||host.endsWith(".terabox.com")||
               host.equals("dubox.com")||host.endsWith(".dubox.com")||
                   host.equals("freeterabox.com")||host.endsWith(".freeterabox.com"))
                request.setRequestProperty("Cookie",cookie());
            try{
                int response=request.getResponseCode();
                if(response>=300&&response<400){
                    String redirect=request.getHeaderField("Location");
                    if(redirect==null||redirect.isEmpty())throw new IOException("Thumbnail redirect missing");
                    url=new URL(url,redirect);
                    if(!"https".equalsIgnoreCase(url.getProtocol()))
                        throw new IOException("Insecure thumbnail redirect");
                    continue;
                }
                if(response!=200&&response!=206)throw new IOException("Thumbnail HTTP "+response);
                File tmp=new File(shard,cached.getName()+"."+java.util.UUID.randomUUID()+".part");
                try(InputStream in=request.getInputStream();
                    FileOutputStream out=new FileOutputStream(tmp)){
                    byte[] buffer=new byte[16384];int n;long total=0;
                    while((n=in.read(buffer))!=-1){
                        if(n==0)continue;
                        total+=n;
                        if(total>3L*1024*1024)throw new IOException("Server thumbnail too large");
                        out.write(buffer,0,n);
                    }
                }catch(Exception ex){tmp.delete();throw ex;}
                if(tmp.length()<=50){tmp.delete();throw new IOException("Empty server thumbnail");}
                if(!tmp.renameTo(cached)){
                    if(!cached.isFile())throw new IOException("Cannot retain private thumbnail");
                    tmp.delete();
                }
                // Enumeration+sorting on EVERY new thumbnail becomes quadratic
                // for large libraries. Maintenance is amortized over 128 writes.
                if((thumbnailWrites.incrementAndGet()&63)==0)pruneCovers(shard);
                return new FileInputStream(cached);
            }finally{request.disconnect();}
        }
        throw new IOException("Too many thumbnail redirects");
    }
    public void save(String path,OutputStream output) throws Exception{
        try(InputStream input=open(path)){
            byte[] bytes=new byte[128*1024];int n;
            while((n=input.read(bytes))>=0)output.write(bytes,0,n);
        }
    }
    /**
     * Only provider metadata determines a missing TeraBox preview. A provider
     * placeholder returned as a valid image is NOT automatically diagnosed as
     * restricted; the owner can flag those through Rounder's file actions.
     * An absent HTTPS thumbnail is an observable, accurate condition.
     */
    public static boolean previewUnavailable(JSONObject source){
        if(source==null||source.optInt("isdir",0)!=0||
           !image(source.optString("server_filename","")))return false;
        JSONObject urls=source.optJSONObject("thumbs");
        if(urls==null)return true;
        for(String key:new String[]{"url1","url2","url3"}){
            String value=urls.optString(key,"");
            if(value.startsWith("https://"))return false;
        }
        return true;
    }
    public static JSONObject mapEntry(JSONObject source) throws Exception{
        String name=source.optString("server_filename","");
        String path=source.optString("path","");
        if(name.isEmpty()||path.isEmpty())throw new IOException("Cloud item missing name/path");
        boolean folder=source.optInt("isdir",0)!=0;
        long size=source.optLong("size",-1);
        long modified=source.optLong("server_mtime",0)*1000L;
        return new JSONObject().put("id",path).put("path",path)
            .put("name",name).put("title",name).put("folder",folder)
            .put("size",size).put("modified",modified)
            .put("mime",folder?"vnd.android.document/directory":typeFor(name))
            .put("uri","fgterabox://file/"+Uri.encode(path))
            .put("terabox",true)
            .put("previewUnavailable",!folder&&previewUnavailable(source));
    }
}
