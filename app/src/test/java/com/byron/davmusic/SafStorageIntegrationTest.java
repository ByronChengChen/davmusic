package com.byron.davmusic;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.shadows.ShadowContentResolver;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk=34)
public class SafStorageIntegrationTest {
    Context context;LocalCacheManager cache;TestDocuments provider;Uri tree;
    @Before public void setup() throws Exception {
        context=RuntimeEnvironment.getApplication();
        context.getSharedPreferences("davmusic_cache",0).edit().clear().commit();
        java.lang.reflect.Field instance=LocalCacheManager.class.getDeclaredField("instance");instance.setAccessible(true);instance.set(null,null);
        provider=new TestDocuments();provider.root=Files.createTempDirectory("documents").toFile();android.content.pm.ProviderInfo info=new android.content.pm.ProviderInfo();info.authority="storage.test";info.exported=true;provider.attachInfo(context,info);
        ShadowContentResolver.registerProviderInternal("storage.test",provider);
        tree=Uri.parse("content://storage.test/tree/root");
        cache=LocalCacheManager.getInstance(context);
    }
    @After public void resetPlayerSingleton() throws Exception {
        java.lang.reflect.Field field=MusicPlayer.class.getDeclaredField("instance");field.setAccessible(true);field.set(null,null);
    }
    String migrate(boolean snapshots,Uri destination) throws Exception {
        assertTrue(cache.beginStorageMigration());
        try{return cache.migrateStorage(snapshots,destination,()->false,s->{});}finally{cache.endStorageMigration();}
    }
    @Test public void snapshotsFileToSafToDefaultKeepSearchAndEpoch() throws Exception {
        WebDAVFile file=new WebDAVFile();file.setServerId("s");file.setRelativePath("a.mp3");file.setDisplayName("a.mp3");file.setContentType("audio/mpeg");
        cache.saveSnapshot("s:",Collections.singletonList(file));long epoch=cache.getSnapshotEpoch();
        migrate(true,tree);assertTrue(cache.storageDescription(true).startsWith("content://"));
        assertEquals(1,cache.loadSnapshot("s:").size());assertEquals(1,cache.loadSearchSnapshots().size());
        cache.saveSnapshotIfCurrent("s:",Collections.emptyList(),epoch);assertEquals(1,cache.loadSnapshot("s:").size());
        cache.saveSnapshot("s:",Collections.emptyList());assertTrue(cache.loadSearchSnapshots().isEmpty());
        migrate(true,null);assertFalse(cache.storageDescription(true).startsWith("content://"));assertNotNull(cache.loadSnapshot("s:"));
        cache.clearSnapshots();assertNull(cache.loadSnapshot("s:"));
    }
    @Test public void downloadsFileSafDefaultDeleteAndUnrelatedFiles() throws Exception {
        File source=cache.getDownloadDestination("s:a.mp3");source.getParentFile().mkdirs();Files.write(source.toPath(),new byte[]{3,4,5});cache.markFileDownloaded("s:a.mp3",source);
        File unrelated=new File(provider.root,"unrelated.txt");Files.write(unrelated.toPath(),new byte[]{7});
        migrate(false,tree);assertTrue(cache.isDownloaded("s:a.mp3"));assertNull(cache.getLocalFile("s:a.mp3"));assertEquals("content",cache.getLocalUri("s:a.mp3").getScheme());assertFalse(source.exists());
        provider.denied=true;assertFalse(cache.isDownloaded("s:a.mp3"));assertTrue(cache.hasDownloadMapping("s:a.mp3"));assertEquals(DirectoryDeletion.Outcome.FAILED,cache.deleteDownloadedCopy("s:a.mp3"));provider.denied=false;
        migrate(false,null);assertTrue(cache.isDownloaded("s:a.mp3"));assertTrue(unrelated.exists());
        assertEquals(DirectoryDeletion.Outcome.DELETED,cache.deleteDownloadedCopy("s:a.mp3"));assertFalse(cache.hasDownloadMapping("s:a.mp3"));
    }
    @Test public void cancellationAndReadOnlyPreserveConfigurationAndBytes() throws Exception {
        File source=cache.getDownloadDestination("s:a.mp3");source.getParentFile().mkdirs();Files.write(source.toPath(),new byte[]{8});cache.markFileDownloaded("s:a.mp3",source);
        String root=cache.storageDescription(false);assertTrue(cache.beginStorageMigration());
        try{cache.migrateStorage(false,tree,()->true,s->{});fail();}catch(IOException expected){}finally{cache.endStorageMigration();}
        assertEquals(root,cache.storageDescription(false));assertTrue(source.exists());assertTrue(cache.isDownloaded("s:a.mp3"));
        provider.denied=true;
        try{migrate(false,tree);fail();}catch(IOException expected){}assertEquals(root,cache.storageDescription(false));assertTrue(source.exists());
    }
    @Test public void playerResolvesMigratedCurrentAndNextFromMapNotStaleMetadata() throws Exception {
        WebDAVFile a=new WebDAVFile(),b=new WebDAVFile();
        a.setServerId("s");a.setRelativePath("a.mp3");a.setDisplayName("a.mp3");
        b.setServerId("s");b.setRelativePath("b.mp3");b.setDisplayName("b.mp3");
        for(WebDAVFile f:Arrays.asList(a,b)) {File local=cache.getDownloadDestination(f.getCacheKey());Files.write(local.toPath(),new byte[]{1});cache.markFileDownloaded(f.getCacheKey(),local);f.setLocalPath(local.getPath());}
        migrate(false,tree);
        MusicPlayer player=MusicPlayer.getInstance(context);
        java.lang.reflect.Method resolve=MusicPlayer.class.getDeclaredMethod("resolvePlayUrl",WebDAVFile.class);resolve.setAccessible(true);
        assertEquals(cache.getLocalUri(a.getCacheKey()).toString(),resolve.invoke(player,a));
        assertEquals(cache.getLocalUri(b.getCacheKey()).toString(),resolve.invoke(player,b));
        player.setPlaylist(Arrays.asList(a,b),0);
        java.lang.reflect.Field pending=MusicPlayer.class.getDeclaredField("pendingReleaseCacheKey");pending.setAccessible(true);pending.set(player,b.getCacheKey());
        assertTrue(player.localDeletionProtectedKeys().contains(b.getCacheKey()));pending.set(player,null);
        provider.denied=true;assertNull(resolve.invoke(player,a));assertTrue(cache.hasDownloadMapping(a.getCacheKey()));provider.denied=false;
        player.stop();
    }
    @Test public void interruptionAfterFirstCopyRollsBackAndKeepsMap() throws Exception {
        File source=cache.getDownloadDestination("s:a.mp3");Files.write(source.toPath(),new byte[]{1,2,3});cache.markFileDownloaded("s:a.mp3",source);
        String original=cache.getLocalLocation("s:a.mp3");java.util.concurrent.atomic.AtomicBoolean cancel=new java.util.concurrent.atomic.AtomicBoolean();
        assertTrue(cache.beginStorageMigration());
        try {cache.migrateStorage(false,tree,cancel::get,s->cancel.set(true));fail();}
        catch(IOException expected){}finally{cache.endStorageMigration();}
        assertEquals(original,cache.getLocalLocation("s:a.mp3"));assertTrue(source.exists());
        assertFalse(context.getSharedPreferences("davmusic_cache",0).contains("storage_migration"));
    }
    @Test public void cleanupFailureIsReportedAndRetriedAfterRestart() throws Exception {
        File source=cache.getDownloadDestination("s:a.mp3");Files.write(source.toPath(),new byte[]{1});cache.markFileDownloaded("s:a.mp3",source);
        migrate(false,tree);String old=cache.getLocalLocation("s:a.mp3");
        assertTrue(cache.beginStorageMigration());
        try {String result=cache.migrateStorage(false,null,()->false,s->provider.denied=true);assertTrue(result.contains("清理失败"));}
        finally{cache.endStorageMigration();}
        assertTrue(cache.isDownloaded("s:a.mp3"));assertNotNull(cache.migrationWarning());
        provider.denied=false;
        java.lang.reflect.Field field=LocalCacheManager.class.getDeclaredField("instance");field.setAccessible(true);field.set(null,null);
        cache=LocalCacheManager.getInstance(context);assertNull(cache.migrationWarning());assertFalse(new StorageIO(context).exists(old));
    }
    @Test public void restartRollsBackOnlyUncommittedTargets() throws Exception {recover(false);}
    @Test public void restartCleansOnlyCommittedSources() throws Exception {recover(true);}
    private void recover(boolean committed) throws Exception {
        File root=Files.createTempDirectory("recovery").toFile();File source=new File(root,"source"),target=new File(root,"target");Files.write(source.toPath(),new byte[]{1});Files.write(target.toPath(),new byte[]{1});
        JSONObject entry=new JSONObject().put("source",source.getPath()).put("target",target.getPath()).put("name","target");
        JSONObject journal=new JSONObject().put("committed",committed).put("sourceRoot",root.getPath()).put("targetRoot",root.getPath()).put("entries",new JSONArray().put(entry));
        context.getSharedPreferences("davmusic_cache",0).edit().putString("storage_migration",journal.toString()).commit();
        java.lang.reflect.Field field=LocalCacheManager.class.getDeclaredField("instance");field.setAccessible(true);field.set(null,null);LocalCacheManager.getInstance(context);
        assertEquals(!committed,source.exists());assertEquals(committed,target.exists());assertFalse(context.getSharedPreferences("davmusic_cache",0).contains("storage_migration"));
    }
    /** Filesystem-backed DocumentsProvider protocol, exercising real ContentResolver streams. */
    public static class TestDocuments extends ContentProvider {
        File root;boolean denied;Map<String,File> files=new HashMap<>();
        void check(){if(denied)throw new SecurityException("revoked or read only");}
        File file(String id){return "root".equals(id)?root:files.get(id);}
        String id(Uri uri){return DocumentsContract.getDocumentId(uri);}
        public boolean onCreate(){return true;}
        public Cursor query(Uri uri,String[] projection,String selection,String[] args,String order){
            check();String[] cols=projection==null?new String[]{"document_id","_display_name","mime_type","_size"}:projection;MatrixCursor c=new MatrixCursor(cols);
            String doc=id(uri);File parent=file(doc);
            if(uri.getPath().endsWith("/children")){
                for(Map.Entry<String,File> entry:files.entrySet())if(entry.getValue().exists()&&entry.getValue().getParentFile().equals(parent))row(c,cols,entry.getKey(),entry.getValue());
            }else if(parent!=null&&parent.exists())row(c,cols,doc,parent);
            return c;
        }
        void row(MatrixCursor c,String[] cols,String id,File f){Object[] values=new Object[cols.length];for(int i=0;i<cols.length;i++)switch(cols[i]){
            case "document_id":values[i]=id;break;case "_display_name":values[i]=f.getName();break;case "mime_type":values[i]=f.isDirectory()?DocumentsContract.Document.MIME_TYPE_DIR:"application/octet-stream";break;case "_size":values[i]=f.length();break;
        }c.addRow(values);}
        public Bundle call(String method,String arg,Bundle extras){
            check();Uri uri=extras.getParcelable("uri");Bundle out=new Bundle();
            if("android:createDocument".equals(method)){
                String name=extras.getString("_display_name"),mime=extras.getString("mime_type"),id=UUID.randomUUID().toString();File f=new File(file(id(uri)),name);
                try{if(DocumentsContract.Document.MIME_TYPE_DIR.equals(mime))f.mkdir();else f.createNewFile();}catch(IOException e){throw new IllegalStateException(e);}
                files.put(id,f);out.putParcelable("uri",DocumentsContract.buildDocumentUri("storage.test",id));
            }else if("android:deleteDocument".equals(method)){File f=file(id(uri));if(f!=null)f.delete();}
            return out;
        }
        public ParcelFileDescriptor openFile(Uri uri,String mode) throws FileNotFoundException {check();File f=file(id(uri));if(f==null)throw new FileNotFoundException();return ParcelFileDescriptor.open(f,ParcelFileDescriptor.parseMode(mode));}
        public String getType(Uri u){return "application/octet-stream";}
        public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
        public int update(Uri u,ContentValues v,String s,String[] a){return 0;}
        public int delete(Uri u,String s,String[] a){return 0;}
    }
}
