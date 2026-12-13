package com.byron.davmusic;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import java.io.File;
import java.nio.file.Files;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class StorageMigrationTest {
    @Test public void defaultDirectoriesRemainUnchanged() throws Exception {
        android.content.Context c=RuntimeEnvironment.getApplication();
        StorageIO io=new StorageIO(c);
        assertEquals(new File(c.getFilesDir(),"snapshots").getAbsolutePath(),io.defaultRoot(true));
        assertEquals(new File(c.getExternalFilesDir(null),"music").getAbsolutePath(),io.defaultRoot(false));
    }
    @Test public void verifiedCopyDoesNotDeleteSource() throws Exception {
        StorageIO io=new StorageIO(RuntimeEnvironment.getApplication());
        File root=Files.createTempDirectory("storage-test").toFile();
        File source=new File(root,"source"), target=new File(root,"target");
        Files.write(source.toPath(),new byte[]{1,2,3});
        io.copyVerified(source.getPath(),target.getPath(),()->false);
        assertArrayEquals(Files.readAllBytes(source.toPath()),Files.readAllBytes(target.toPath()));
        assertTrue(source.exists());
    }
    @Test public void cancelledCopyRetainsSource() throws Exception {
        StorageIO io=new StorageIO(RuntimeEnvironment.getApplication());
        File root=Files.createTempDirectory("storage-cancel").toFile();
        File source=new File(root,"source"), target=new File(root,"target");
        Files.write(source.toPath(),new byte[]{1,2,3});
        try { io.copyVerified(source.getPath(),target.getPath(),()->true); fail(); }
        catch(java.io.IOException expected) { assertTrue(source.exists()); }
    }
}
