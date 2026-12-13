package com.byron.davmusic;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Explicit file/document operations. A document identifier is never a filesystem path. */
final class StorageIO {
    private final Context context;
    StorageIO(Context context) { this.context=context.getApplicationContext(); }
    static boolean content(String path) { return path!=null && path.startsWith("content://"); }
    String defaultRoot(boolean snapshots) throws IOException {
        File base=snapshots?context.getFilesDir():context.getExternalFilesDir(null);
        if(base==null) throw new IOException("外部存储不可用；未切换到其他目录");
        return new File(base,snapshots?"snapshots":"music").getAbsolutePath();
    }
    String treeDocument(Uri tree) { return DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree)).toString(); }
    String name(String path) throws IOException {
        if(!content(path)) return new File(path).getName();
        try(Cursor c=context.getContentResolver().query(Uri.parse(path),new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},null,null,null)) {
            if(c==null || !c.moveToFirst()) throw new IOException("无法读取文档");
            return c.getString(0);
        } catch(RuntimeException e) { throw new IOException("存储授权或介质不可用",e); }
    }
    List<String> list(String root) throws IOException {
        if(!content(root)) {
            File dir=new File(root);
            if(!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建目录: "+root);
            File[] files=dir.listFiles(); if(files==null) throw new IOException("无法读取目录: "+root);
            List<String> out=new ArrayList<>(); for(File f:files) if(f.isFile()) out.add(f.getAbsolutePath()); return out;
        }
        Uri parent=Uri.parse(root);
        Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(parent,DocumentsContract.getDocumentId(parent));
        List<String> out=new ArrayList<>();
        try(Cursor c=context.getContentResolver().query(children,new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_MIME_TYPE},null,null,null)) {
            if(c==null) throw new IOException("无法读取目录");
            while(c.moveToNext()) if(!DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(1)))
                out.add(DocumentsContract.buildDocumentUriUsingTree(parent,c.getString(0)).toString());
        } catch(RuntimeException e) { throw new IOException("存储授权或介质不可用",e); }
        return out;
    }
    String find(String root,String name) throws IOException {
        if(!content(root)) { File f=new File(root,name); return f.exists()?f.getAbsolutePath():null; }
        for(String path:list(root)) if(name.equals(name(path))) return path;
        return null;
    }
    String create(String root,String name) throws IOException {
        if(name.contains("/") || name.equals("..")) throw new IOException("非法文件名");
        if(!content(root)) {
            File dir=new File(root); if(!dir.exists()&&!dir.mkdirs()) throw new IOException("无法创建目录");
            File f=new File(dir,name); if(!f.createNewFile()) throw new IOException("目标已存在"); return f.getAbsolutePath();
        }
        try {
            Uri uri=DocumentsContract.createDocument(context.getContentResolver(),Uri.parse(root),"application/octet-stream",name);
            if(uri==null) throw new IOException("无法创建文件"); return DocumentsContract.buildDocumentUriUsingTree(Uri.parse(root),DocumentsContract.getDocumentId(uri)).toString();
        } catch(RuntimeException e) { throw new IOException("无法写入所选目录",e); }
    }
    String dedicated(Uri tree,boolean snapshots) throws IOException {
        // Always create a new, uniquely owned child. Never adopt/delete a user's existing directory.
        try {
            Uri dir=DocumentsContract.createDocument(context.getContentResolver(),Uri.parse(treeDocument(tree)),
                    DocumentsContract.Document.MIME_TYPE_DIR,"DavMusic-"+(snapshots?"snapshots-":"music-")+UUID.randomUUID());
            if(dir==null) throw new IOException("无法创建应用专用目录"); return DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getDocumentId(dir)).toString();
        } catch(RuntimeException e) { throw new IOException("目录只读或授权失效",e); }
    }
    InputStream read(String path) throws IOException {
        try { InputStream in=content(path)?context.getContentResolver().openInputStream(Uri.parse(path)):new FileInputStream(path);
            if(in==null) throw new IOException("无法打开文件"); return in;
        } catch(RuntimeException e) { throw new IOException("存储不可读",e); }
    }
    OutputStream write(String path) throws IOException {
        try { OutputStream out=content(path)?context.getContentResolver().openOutputStream(Uri.parse(path),"wt"):new FileOutputStream(path);
            if(out==null) throw new IOException("无法写入文件"); return out;
        } catch(RuntimeException e) { throw new IOException("存储不可写",e); }
    }
    byte[] bytes(String path) throws IOException { try(InputStream in=read(path); ByteArrayOutputStream out=new ByteArrayOutputStream()) { byte[] b=new byte[32768];int n;while((n=in.read(b))!=-1)out.write(b,0,n);return out.toByteArray(); } }
    long size(String path) throws IOException {
        if(!content(path)) { File f=new File(path);if(!f.isFile())throw new IOException("文件不可用");return f.length(); }
        try(Cursor c=context.getContentResolver().query(Uri.parse(path),new String[]{DocumentsContract.Document.COLUMN_SIZE},null,null,null)) {
            if(c==null||!c.moveToFirst()||c.isNull(0)) throw new IOException("无法读取文件大小");return c.getLong(0);
        } catch(RuntimeException e) {throw new IOException("介质不可用",e);}
    }
    boolean exists(String path) { if(path==null)return false;try {size(path);return true;}catch(IOException e){return false;} }
    void delete(String path) throws IOException {
        try { if(content(path)) {if(!DocumentsContract.deleteDocument(context.getContentResolver(),Uri.parse(path)))throw new IOException("删除失败");}
            else {File f=new File(path);if(f.exists()&&(!f.isFile()||!f.delete()))throw new IOException("删除失败");}
        }catch(RuntimeException e){throw new IOException("删除失败",e);}
    }
    private byte[] digest(String path) throws IOException {
        try(InputStream in=read(path)) {MessageDigest md=MessageDigest.getInstance("SHA-256");byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)md.update(b,0,n);return md.digest();}
        catch(java.security.NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    void copyVerified(String source,String target,BooleanSupplier cancelled) throws IOException {
        try(InputStream in=read(source);OutputStream out=write(target)) {
            byte[] b=new byte[65536];int n;
            while((n=in.read(b))!=-1) {if(cancelled.getAsBoolean())throw new IOException("已取消，原目录保留");out.write(b,0,n);}
            out.flush();if(out instanceof FileOutputStream)((FileOutputStream)out).getFD().sync();
        }
        if(cancelled.getAsBoolean())throw new IOException("已取消，原目录保留");
        if(!Arrays.equals(digest(source),digest(target)))throw new IOException("复制校验失败，原目录保留");
    }
    void probe(String root) throws IOException {
        String path=create(root,"probe-"+UUID.randomUUID());
        try {try(OutputStream out=write(path)){out.write(73);}if(bytes(path).length!=1)throw new IOException("读写检查失败");}
        finally {delete(path);}
    }
}
